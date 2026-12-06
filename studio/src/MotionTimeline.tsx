import { useEffect, useRef, useState } from "react";
import type {
  CSSProperties,
  PointerEvent as ReactPointerEvent,
  ReactNode,
} from "react";
import {
  ChevronDown,
  ChevronRight,
  ChevronsDownUp,
  DiamondPlus,
  Eye,
  EyeOff,
  GripVertical,
  Minus,
  Pause,
  Play,
  Plus,
  RotateCcw,
  Scissors,
  SkipBack,
  X,
} from "lucide-react";
import { playback, projects } from "./core";
import { emptyEdit, frameTime, modelFrameCount, upsert } from "./editing";
import { captureConstraint } from "./editorActions";
import type { ConstraintKind } from "./editorActions";
import {
  appendPrompt,
  deletePrompts,
  editPrompts,
  promptParts,
  reorderPrompt,
  resizePrompt,
  splitPrompt,
} from "./timeline";
import { freezeLabels } from "./EditingPanel";
import type { Actor, EditState, FreezeGroup } from "./types";

const LABEL = 168;
const labels = {
  poses: "全身关键帧",
  roots: "水平根节点",
  LeftHand: "左手目标",
  RightHand: "右手目标",
  LeftFoot: "左脚目标",
  RightFoot: "右脚目标",
};
type Track = "poses" | "roots" | "effectors" | "frozen";
const defaultOrder: Track[] = ["poses", "roots", "effectors", "frozen"];
function initialView() {
  try {
    return {
      effectorsCollapsed: true,
      ...JSON.parse(
        localStorage.getItem("kimodo-editor-timeline-view") || "{}",
      ),
    };
  } catch {
    return { effectorsCollapsed: true };
  }
}

/** Native motion-editing timeline: prompts and constraints belong to one action. */
export function MotionTimeline({
  actor,
  actors,
  time,
  seek,
  selectActor,
  onJoint,
  selectedPrompts,
  selectPrompts,
  fail,
  progress,
  phase,
}: {
  actor: Actor;
  actors: Actor[];
  time: number;
  seek: (t: number) => void;
  selectActor: (id: string) => void;
  onJoint: (joint: number | null, kind?: "pose" | "root") => void;
  selectedPrompts: number[];
  selectPrompts: (indices: number[]) => void;
  fail: (error: unknown) => void;
  progress?: number | null;
  phase?: string;
}) {
  const [view, setView] = useState(initialView);
  const [zoom, setZoom] = useState(1);
  const [width, setWidth] = useState(650);
  const [draft, setDraft] = useState<Partial<Actor> | null>(null);
  const [dropPrompt, setDropPrompt] = useState<number | null>(null);
  const [editingPrompt, setEditingPrompt] = useState<number | null>(null);
  const [menu, setMenu] = useState<{
    x: number;
    y: number;
    time: number;
    kind?: ConstraintKind;
    prompt?: number;
  } | null>(null);
  const [span, setSpan] = useState<{
    group: FreezeGroup;
    start: number;
    end: number;
  } | null>(null);
  const scroll = useRef<HTMLDivElement>(null),
    grid = useRef<HTMLDivElement>(null);
  const abortDrag = useRef<(() => void) | null>(null);
  useEffect(() => () => abortDrag.current?.(), [actor.id, projects.project.id]);
  const visible = { ...actor, ...draft },
    parts = promptParts(visible),
    edit = actor.edit || emptyEdit();
  const extent = Math.max(0.5, actor.duration * 1.2),
    available = Math.max(260, width - LABEL - 12);
  const pixels = (available * zoom) / extent,
    laneWidth = pixels * extent;
  const tickStep =
    [1 / 30, 0.1, 0.25, 0.5, 1, 2, 5, 10].find((n) => n * pixels >= 55) || 10;
  const decimals =
    tickStep < 0.1 ? 3 : tickStep < 1 ? (tickStep === 0.25 ? 2 : 1) : 0;
  const order: Track[] =
    Array.isArray(view.order) &&
    view.order.length === 4 &&
    new Set(view.order).size === 4 &&
    view.order.every((v: Track) => defaultOrder.includes(v))
      ? view.order
      : defaultOrder;
  const patchView = (patch: object) =>
    setView((current: object) => ({ ...current, ...patch }));
  useEffect(() => {
    localStorage.setItem("kimodo-editor-timeline-view", JSON.stringify(view));
  }, [view]);
  useEffect(() => {
    const element = scroll.current;
    if (!element) return;
    const observer = new ResizeObserver(() => setWidth(element.clientWidth));
    observer.observe(element);
    return () => observer.disconnect();
  }, []);
  useEffect(() => {
    setDraft(null);
    setEditingPrompt(null);
    setMenu(null);
    setSpan(null);
  }, [actor.id]);
  useEffect(() => {
    if (!menu) return;
    const close = () => setMenu(null);
    window.addEventListener("pointerdown", close);
    return () => window.removeEventListener("pointerdown", close);
  }, [menu]);

  const valueAt = (clientX: number, snap = false) => {
    const start = (grid.current?.getBoundingClientRect().left || 0) + LABEL;
    const value = Math.max(
      0,
      Math.min(actor.duration, (clientX - start) / pixels),
    );
    return snap ? frameTime(value, actor.duration) : value;
  };
  const update = (patch: Partial<Actor>) => projects.actor(actor.id, patch);
  const changeEdit = (patch: Partial<EditState>) =>
    update({ edit: { ...edit, ...patch }, appliedEditClipId: undefined });
  const run = (action: () => void) => {
    try {
      action();
    } catch (error) {
      fail(error);
    }
  };
  const addKey = (kind: ConstraintKind, t = time) => {
    playback.playing = false;
    void captureConstraint(actor, t, kind)
      .then((t) => {
        seek(t);
        if (kind === "poses" || kind === "roots")
          onJoint(0, kind === "roots" ? "root" : "pose");
      })
      .catch(fail);
  };
  const bindDrag = (
    event: ReactPointerEvent<HTMLElement>,
    move: (e: PointerEvent) => void,
    finish: (e: PointerEvent) => void,
    cancel = () => {},
  ) => {
    event.preventDefault();
    event.stopPropagation();
    abortDrag.current?.();
    grid.current
      ?.closest<HTMLElement>("section")
      ?.focus({ preventScroll: true });
    const element = event.currentTarget,
      pointer = event.pointerId;
    element.setPointerCapture(pointer);
    const cleanup = () => {
      abortDrag.current = null;
      element.removeEventListener("pointermove", move);
      element.removeEventListener("pointerup", up);
      element.removeEventListener("pointercancel", abort);
      element.removeEventListener("lostpointercapture", abort);
      if (element.hasPointerCapture(pointer))
        element.releasePointerCapture(pointer);
    };
    const up = (e: PointerEvent) => {
      cleanup();
      finish(e);
    };
    const abort = () => {
      cleanup();
      cancel();
    };
    abortDrag.current = abort;
    element.addEventListener("pointermove", move);
    element.addEventListener("pointerup", up);
    element.addEventListener("pointercancel", abort);
    element.addEventListener("lostpointercapture", abort);
  };
  const scrub = (event: ReactPointerEvent<HTMLElement>) => {
    if (event.button !== 0) return;
    playback.playing = false;
    seek(valueAt(event.clientX));
    bindDrag(
      event,
      (e) => seek(valueAt(e.clientX)),
      (e) => seek(valueAt(e.clientX)),
    );
  };
  const setScale = (next: number, anchor = time, offset?: number) => {
    const element = scroll.current;
    if (!element) return;
    next = Math.min(16, Math.max(1, next));
    const screen = offset ?? LABEL + anchor * pixels - element.scrollLeft;
    setZoom(next);
    requestAnimationFrame(() => {
      element.scrollLeft =
        LABEL + anchor * ((available * next) / extent) - screen;
    });
  };
  const lineScrub = (event: ReactPointerEvent<HTMLElement>) => {
    if (event.button !== 0) return;
    playback.playing = false;
    const start = event.clientX;
    let moved = false;
    bindDrag(
      event,
      (e) => {
        moved ||= Math.abs(e.clientX - start) >= 3;
        if (moved) seek(valueAt(e.clientX));
      },
      (e) => {
        if (moved) seek(valueAt(e.clientX));
        else {
          const lane = document
            .elementsFromPoint(e.clientX, e.clientY)
            .find((el) => el.matches(".constraint-lane[data-track]")) as
            | HTMLElement
            | undefined;
          const kind = lane?.dataset.track;
          if (kind && kind in labels)
            addKey(kind as ConstraintKind, valueAt(e.clientX));
          else seek(valueAt(e.clientX));
        }
      },
    );
  };
  useEffect(() => {
    const element = scroll.current;
    if (!element) return;
    const wheel = (event: WheelEvent) => {
      if (event.ctrlKey || event.metaKey) {
        event.preventDefault();
        const offset = event.clientX - element.getBoundingClientRect().left;
        setScale(
          zoom * (event.deltaY < 0 ? 1.2 : 1 / 1.2),
          valueAt(event.clientX),
          offset,
        );
      } else if (event.shiftKey) {
        event.preventDefault();
        element.scrollLeft += event.deltaY || event.deltaX;
      }
    };
    element.addEventListener("wheel", wheel, { passive: false });
    return () => element.removeEventListener("wheel", wheel);
  }, [zoom, pixels, actor.duration, width]);
  const createPrompt = (at = time, split = false) =>
    run(() => {
      if (split) {
        const result = splitPrompt(actor, at);
        update(result.patch);
        selectPrompts([result.index]);
      } else {
        const patch = appendPrompt(actor);
        update(patch);
        const index = (patch.segments?.length || 1) - 1;
        selectPrompts([index]);
      }
    });
  const promptDrag = (
    event: ReactPointerEvent<HTMLElement>,
    index: number,
    resizing = false,
  ) => {
    if (event.button !== 0) return;
    if (event.shiftKey && !resizing) {
      event.preventDefault();
      event.stopPropagation();
      createPrompt(valueAt(event.clientX), true);
      return;
    }
    const base = projects.project,
      start = event.clientX;
    let moved = false,
      target = index,
      next: Partial<Actor> | null = null;
    if (event.ctrlKey || event.metaKey)
      selectPrompts(
        selectedPrompts.includes(index)
          ? selectedPrompts.filter((i) => i !== index)
          : [...selectedPrompts, index],
      );
    else if (!selectedPrompts.includes(index)) selectPrompts([index]);
    bindDrag(
      event,
      (e) => {
        if (Math.abs(e.clientX - start) < 4 && !moved) return;
        moved = true;
        if (resizing) {
          const end = parts[index].end + (e.clientX - start) / pixels;
          try {
            next = resizePrompt(actor, index, end);
            setDraft(next);
          } catch {
            /* Keep the last valid boundary. */
          }
        } else {
          const at = valueAt(e.clientX);
          target = parts.findIndex(
            (p, i) => at <= (p.end + (parts[i - 1]?.end || 0)) / 2,
          );
          if (target < 0) target = parts.length - 1;
          setDropPrompt(target);
        }
      },
      () => {
        setDropPrompt(null);
        setDraft(null);
        if (!moved) return;
        if (
          projects.project.id !== base.id ||
          projects.project.revision !== base.revision
        ) {
          fail(new Error("拖动期间工程已修改，请重新拖动"));
          return;
        }
        run(() => {
          if (resizing && next) update(next);
          else if (!resizing && target !== index) {
            update(reorderPrompt(actor, index, target));
            selectPrompts([target]);
          }
        });
      },
      () => {
        setDraft(null);
        setDropPrompt(null);
      },
    );
  };
  const removeKey = (kind: ConstraintKind, index: number) => {
    if (kind === "poses" || kind === "roots")
      changeEdit({ [kind]: edit[kind].filter((_, i) => i !== index) });
    else
      changeEdit({ effectors: edit.effectors.filter((_, i) => i !== index) });
  };
  const marker = (
    kind: ConstraintKind,
    key: { time: number },
    index: number,
  ) => (
    <button
      key={kind + index}
      type="button"
      className={
        "key-marker " +
        (kind === "poses" || kind === "roots" ? kind : "effectors")
      }
      style={{ left: key.time * pixels }}
      title={`${labels[kind]} ${key.time.toFixed(3)} s · 拖动移动，右键删除`}
      aria-label={`${labels[kind]} ${key.time.toFixed(3)} 秒`}
      onContextMenu={(e) => {
        e.preventDefault();
        e.stopPropagation();
        removeKey(kind, index);
      }}
      onDoubleClick={(e) => {
        e.stopPropagation();
        seek(key.time);
        if (kind === "poses" || kind === "roots")
          onJoint(0, kind === "roots" ? "root" : "pose");
      }}
      onPointerDown={(event) => {
        if (event.button !== 0) return;
        playback.playing = false;
        seek(key.time);
        const start = event.clientX,
          element = event.currentTarget,
          base = projects.project;
        let next = key.time,
          moved = false;
        bindDrag(
          event,
          (e) => {
            if (Math.abs(e.clientX - start) < 3 && !moved) return;
            moved = true;
            next = frameTime(
              key.time + (e.clientX - start) / pixels,
              actor.duration,
            );
            element.style.left = next * pixels + "px";
            seek(next);
          },
          () => {
            if (!moved) return;
            if (
              base.id !== projects.project.id ||
              base.revision !== projects.project.revision
            ) {
              element.style.left = key.time * pixels + "px";
              fail(new Error("拖动期间工程已修改，请重新移动关键帧"));
              return;
            }
            const values =
              kind === "poses" || kind === "roots"
                ? edit[kind]
                : edit.effectors;
            if (
              values.some(
                (k, i) =>
                  i !== index &&
                  Math.abs(k.time - next) < 1e-5 &&
                  (!("joint" in k) || k.joint === kind),
              )
            ) {
              element.style.left = key.time * pixels + "px";
              fail(new Error("目标位置已有同类关键帧，请先移动或删除它"));
              return;
            }
            if (kind === "poses")
              changeEdit({
                poses: upsert(
                  edit.poses.filter((_, i) => i !== index),
                  { ...edit.poses[index], time: next },
                ),
              });
            else if (kind === "roots")
              changeEdit({
                roots: upsert(
                  edit.roots.filter((_, i) => i !== index),
                  { ...edit.roots[index], time: next },
                ),
              });
            else
              changeEdit({
                effectors: [
                  ...edit.effectors.filter((_, i) => i !== index),
                  { ...edit.effectors[index], time: next },
                ].sort((a, b) => a.time - b.time),
              });
          },
          () => {
            element.style.left = key.time * pixels + "px";
            seek(key.time);
          },
        );
      }}
    >
      {kind === "poses" ? "◆" : kind === "roots" ? "◇" : "●"}
    </button>
  );
  const reorderTrack = (from: Track, to: Track) => {
    const values = order.filter((v) => v !== from);
    values.splice(values.indexOf(to), 0, from);
    patchView({ order: values });
  };
  const rowLabel = (name: ReactNode, track?: Track, extra?: ReactNode) => (
    <div
      className="track-label native-track-label"
      onDragOver={(e) => {
        if (track) e.preventDefault();
      }}
      onDrop={(e) => {
        e.preventDefault();
        const from = e.dataTransfer.getData(
          "application/x-kimodo-track",
        ) as Track;
        if (track && from !== track && defaultOrder.includes(from))
          reorderTrack(from, track);
      }}
    >
      {track && (
        <span
          className="track-grip"
          draggable
          title="拖动调整轨道顺序"
          onDragStart={(e) =>
            e.dataTransfer.setData("application/x-kimodo-track", track)
          }
        >
          <GripVertical size={12} />
        </span>
      )}
      <span>{name}</span>
      {extra}
    </div>
  );
  const keyRow = (kind: ConstraintKind) => (
    <div className="native-key-row" key={kind}>
      {rowLabel(
        labels[kind],
        kind === "poses" || kind === "roots" ? kind : undefined,
        <button
          className="lane-add"
          aria-label={`在光标创建${labels[kind]}`}
          onClick={() => addKey(kind)}
        >
          <Plus size={12} />
        </button>,
      )}
      <div
        className={"constraint-lane " + kind}
        data-track={kind}
        style={{ width: laneWidth }}
        onContextMenu={(e) => {
          e.preventDefault();
          setMenu({
            x: e.clientX,
            y: e.clientY,
            kind,
            time: valueAt(e.clientX, true),
          });
        }}
        onPointerDown={(event) => {
          if (event.button !== 0 || event.target !== event.currentTarget)
            return;
          const start = valueAt(event.clientX, true);
          if (event.ctrlKey || event.metaKey) {
            const group: FreezeGroup =
              kind === "poses"
                ? "all"
                : kind === "roots"
                  ? "root"
                  : kind.startsWith("Left")
                    ? kind.endsWith("Hand")
                      ? "leftArm"
                      : "leftLeg"
                    : kind.endsWith("Hand")
                      ? "rightArm"
                      : "rightLeg";
            let end = start;
            bindDrag(
              event,
              (e) => {
                end = valueAt(e.clientX, true);
                setSpan({
                  group,
                  start: Math.min(start, end),
                  end: Math.max(start, end),
                });
              },
              () => {
                setSpan(null);
                if (Math.abs(end - start) > 1e-5)
                  changeEdit({
                    frozen: [
                      ...edit.frozen,
                      {
                        group,
                        start: Math.min(start, end),
                        end: Math.max(start, end),
                      },
                    ],
                  });
              },
              () => setSpan(null),
            );
          } else addKey(kind, start);
        }}
      >
        {(kind === "poses" || kind === "roots"
          ? edit[kind]
          : edit.effectors
        ).map((k, i) =>
          !("joint" in k) || k.joint === kind ? marker(kind, k, i) : null,
        )}
        {!(
          kind === "poses" || kind === "roots"
            ? edit[kind]
            : edit.effectors.filter((k) => k.joint === kind)
        ).length && (
          <span className="lane-empty-hint">单击创建 · Ctrl 拖动冻结区间</span>
        )}
      </div>
    </div>
  );
  const step = (amount: number) => {
    playback.playing = false;
    seek(
      frameTime(
        time +
          (amount * actor.duration) / (modelFrameCount(actor.duration) - 1),
        actor.duration,
      ),
    );
  };
  return (
    <section
      className="timeline motion-editor-timeline"
      aria-label="动作时间轴"
      tabIndex={0}
      onKeyDown={(e) => {
        if ((e.target as HTMLElement).closest("input,textarea,select")) return;
        if (e.key === "ArrowLeft" || e.key === "ArrowRight") {
          e.preventDefault();
          e.stopPropagation();
          step((e.key === "ArrowRight" ? 1 : -1) * (e.shiftKey ? 10 : 1));
        }
      }}
    >
      <div className="playback-bar native-playback">
        <button
          className="icon-button"
          title="返回起点"
          aria-label="返回起点"
          onClick={() => seek(0)}
        >
          <SkipBack size={15} />
        </button>
        <button
          className="icon-button"
          aria-label={playback.playing ? "暂停" : "播放"}
          onClick={() => {
            playback.playing = !playback.playing;
            seek(time);
          }}
        >
          {playback.playing ? <Pause size={17} /> : <Play size={17} />}
        </button>
        <span className="timecode">
          {time.toFixed(3)}
          <small> / {actor.duration.toFixed(2)} s</small>
        </span>
        <button
          className="quick-pose"
          title="在当前姿势创建全身关键帧 K"
          aria-label="快速创建全身关键帧 K"
          onClick={() => addKey("poses")}
        >
          <DiamondPlus size={14} />
          全身关键帧 <kbd>K</kbd>
        </button>
        <button title="创建当前根位置约束" onClick={() => addKey("roots")}>
          <Plus size={13} />
          根节点
        </button>
        <button
          title="创建提示词条带，不创建新人物"
          onClick={() => createPrompt()}
        >
          <Plus size={13} />
          提示词条带
        </button>
        <button
          aria-label="在光标处分段提示词"
          title="光标处分段，或 Shift 单击条带"
          disabled={!parts.length}
          onClick={() => createPrompt(time, true)}
        >
          <Scissors size={13} />
        </button>
        <span className="toolbar-spacer" />
        <select
          aria-label="播放速度"
          value={playback.speed}
          onChange={(e) => {
            playback.speed = Number(e.target.value);
            seek(time);
          }}
        >
          {[0.25, 0.5, 1, 1.5, 2].map((n) => (
            <option key={n} value={n}>
              {n}×
            </option>
          ))}
        </select>
        <button
          className={"icon-button " + (playback.loop ? "active" : "")}
          aria-label="循环播放"
          onClick={() => {
            playback.loop = !playback.loop;
            seek(time);
          }}
        >
          <RotateCcw size={14} />
        </button>
      </div>
      <div className="timeline-tools">
        <select
          aria-label="当前编辑动作对象"
          value={actor.id}
          onChange={(e) => selectActor(e.target.value)}
        >
          {actors.map((a) => (
            <option key={a.id} value={a.id}>
              {a.name}
            </option>
          ))}
        </select>
        <button
          aria-label={view.allCollapsed ? "展开所有轨道" : "折叠所有轨道"}
          onClick={() =>
            patchView({
              allCollapsed: !view.allCollapsed,
              constraintsCollapsed: false,
              effectorsCollapsed: false,
            })
          }
        >
          <ChevronsDownUp size={13} />
          {view.allCollapsed ? "展开轨道" : "折叠轨道"}
        </button>
        <button
          className={actor.preview ? "preview-on" : ""}
          aria-label={actor.preview ? "关闭当前动作预览" : "开启当前动作预览"}
          onClick={() => update({ preview: !actor.preview })}
        >
          {actor.preview ? <Eye size={13} /> : <EyeOff size={13} />}动作预览
        </button>
        <span className="timeline-tools-hint">中键平移 · Ctrl 滚轮缩放</span>
        <span className="toolbar-spacer" />
        <button
          aria-label="缩小时间轴"
          disabled={zoom <= 1}
          onClick={() => setScale(zoom / 1.4)}
        >
          <Minus size={13} />
        </button>
        <span className="zoom-value">{Math.round(zoom * 100)}%</span>
        <button
          aria-label="放大时间轴"
          disabled={zoom >= 16}
          onClick={() => setScale(zoom * 1.4)}
        >
          <Plus size={13} />
        </button>
        <button
          onClick={() => {
            setZoom(1);
            if (scroll.current) scroll.current.scrollLeft = 0;
          }}
        >
          适配
        </button>
      </div>
      <div
        className="timeline-scroll native-timeline-scroll"
        ref={scroll}
        onPointerDownCapture={(event) => {
          if (event.button !== 1) return;
          const element = event.currentTarget,
            x = event.clientX,
            y = event.clientY,
            left = element.scrollLeft,
            top = element.scrollTop;
          bindDrag(
            event,
            (e) => {
              element.scrollLeft = left + x - e.clientX;
              element.scrollTop = top + y - e.clientY;
            },
            () => {},
          );
        }}
      >
        <div
          className="native-timeline-grid"
          ref={grid}
          style={
            {
              width: LABEL + laneWidth,
              "--lane-pixels": pixels + "px",
            } as CSSProperties
          }
        >
          <div className="time-ruler native-time-ruler">
            {rowLabel("时间 / 秒")}
            <div
              className="ruler-area"
              style={{ width: laneWidth, flex: "none", margin: 0 }}
              onPointerDown={scrub}
            >
              {Array.from(
                {
                  length: Math.floor(extent / tickStep) + 1,
                },
                (_, i) => {
                  const value = i * tickStep;
                  return (
                    <span key={i} style={{ left: value * pixels }}>
                      {value.toFixed(decimals)}
                    </span>
                  );
                },
              )}
              <button
                className="native-playhead-handle"
                style={{ left: time * pixels }}
                aria-label="拖动播放光标"
                title="拖动定位"
                onPointerDown={scrub}
              />
            </div>
          </div>
          <div className="native-track-group">
            {rowLabel(
              <button
                onClick={() => patchView({ allCollapsed: !view.allCollapsed })}
              >
                {view.allCollapsed ? (
                  <ChevronRight size={13} />
                ) : (
                  <ChevronDown size={13} />
                )}
                提示词 <small>{parts.length} 段</small>
              </button>,
            )}
            <div className="group-summary">
              {phase || "生成同一动作的不同阶段，约束独立保存在下方轨道"}
            </div>
          </div>
          {!view.allCollapsed && (
            <div className="native-prompt-row track-row selected">
              {rowLabel(
                "动作描述",
                undefined,
                <button
                  className="lane-add"
                  aria-label="添加提示词条带"
                  onClick={() => createPrompt()}
                >
                  <Plus size={12} />
                </button>,
              )}
              <div
                className="track-lane native-prompt-lane"
                data-track="prompts"
                style={{ width: laneWidth }}
                onPointerDown={(event) => {
                  if (event.target === event.currentTarget) scrub(event);
                }}
                onDoubleClick={(e) => {
                  if (e.target === e.currentTarget)
                    createPrompt(
                      valueAt(e.clientX),
                      parts.some((p) => valueAt(e.clientX) < p.end),
                    );
                }}
                onContextMenu={(e) => {
                  if (e.target === e.currentTarget) {
                    e.preventDefault();
                    setMenu({
                      x: e.clientX,
                      y: e.clientY,
                      time: valueAt(e.clientX),
                    });
                  }
                }}
              >
                {parts.map((part, i) => (
                  <button
                    key={i}
                    className={
                      "prompt-strip native-prompt-strip " +
                      (selectedPrompts.includes(i) ? "selected " : "") +
                      (dropPrompt === i ? "drop-target" : "")
                    }
                    style={{
                      left: (parts[i - 1]?.end || 0) * pixels,
                      width: Math.max(
                        18,
                        (part.end - (parts[i - 1]?.end || 0)) * pixels,
                      ),
                    }}
                    aria-label={`提示词条带 ${i + 1}`}
                    title="双击编辑 · 拖动调整分段顺序 · 右缘调时长 · Ctrl 多选 · Shift 单击分段"
                    onPointerDown={(e) => promptDrag(e, i)}
                    onDoubleClick={(e) => {
                      e.stopPropagation();
                      selectPrompts([i]);
                      setEditingPrompt(i);
                    }}
                    onContextMenu={(e) => {
                      e.preventDefault();
                      e.stopPropagation();
                      if (!selectedPrompts.includes(i)) selectPrompts([i]);
                      setMenu({
                        x: e.clientX,
                        y: e.clientY,
                        time: valueAt(e.clientX),
                        prompt: i,
                      });
                    }}
                  >
                    <span className="strip-marker" />
                    <span>{part.prompt || "双击输入提示词"}</span>
                    {phase && (
                      <span
                        className="strip-progress"
                        style={{
                          width:
                            progress == null ? "35%" : progress * 100 + "%",
                        }}
                      />
                    )}
                    <span
                      className="prompt-edge"
                      role="separator"
                      aria-label={`调整提示词 ${i + 1} 结束时间`}
                      onPointerDown={(e) => promptDrag(e, i, true)}
                    />
                  </button>
                ))}
                {!parts.length && (
                  <button
                    className="create-prompt-hint"
                    onClick={() => createPrompt()}
                  >
                    <Plus size={14} />
                    创建提示词条带
                  </button>
                )}
              </div>
            </div>
          )}
          <div className="native-track-group">
            {rowLabel(
              <button
                onClick={() =>
                  patchView({
                    allCollapsed: false,
                    constraintsCollapsed: !view.constraintsCollapsed,
                  })
                }
              >
                {view.allCollapsed || view.constraintsCollapsed ? (
                  <ChevronRight size={13} />
                ) : (
                  <ChevronDown size={13} />
                )}
                约束轨道{" "}
                <small>
                  {edit.poses.length +
                    edit.roots.length +
                    edit.effectors.length}{" "}
                  帧
                </small>
              </button>,
            )}
            <div className="group-summary">
              单击空白创建关键帧 · 拖动标记移动 · 右键删除 · Ctrl 拖动冻结
            </div>
          </div>
          {!view.allCollapsed &&
            !view.constraintsCollapsed &&
            order.map((track) =>
              track === "poses" || track === "roots" ? (
                keyRow(track)
              ) : track === "effectors" ? (
                <div key={track}>
                  <div className="native-key-row effector-group">
                    {rowLabel(
                      <button
                        onClick={() =>
                          patchView({
                            effectorsCollapsed: !view.effectorsCollapsed,
                          })
                        }
                      >
                        {view.effectorsCollapsed ? (
                          <ChevronRight size={12} />
                        ) : (
                          <ChevronDown size={12} />
                        )}
                        手脚目标
                      </button>,
                      "effectors",
                    )}
                    <div className="group-summary">
                      {edit.effectors.length
                        ? `${edit.effectors.length} 个手脚位置条件`
                        : "展开添加左右手脚目标"}
                    </div>
                  </div>
                  {!view.effectorsCollapsed &&
                    (
                      [
                        "LeftHand",
                        "RightHand",
                        "LeftFoot",
                        "RightFoot",
                      ] as ConstraintKind[]
                    ).map(keyRow)}
                </div>
              ) : (
                <div className="native-key-row frozen-row" key={track}>
                  {rowLabel("冻结 / 重生成选区", "frozen")}
                  <div
                    className="constraint-lane"
                    style={{ width: laneWidth }}
                    data-track="selection"
                    onPointerDown={(event) => {
                      if (
                        event.button !== 0 ||
                        event.target !== event.currentTarget
                      )
                        return;
                      const start = valueAt(event.clientX, true);
                      let end = start;
                      bindDrag(
                        event,
                        (e) => {
                          end = valueAt(e.clientX, true);
                          setSpan({
                            group: "all",
                            start: Math.min(start, end),
                            end: Math.max(start, end),
                          });
                        },
                        () => {
                          setSpan(null);
                          if (Math.abs(end - start) > 1e-5)
                            changeEdit({
                              selection: [
                                Math.min(start, end),
                                Math.max(start, end),
                              ],
                            });
                        },
                        () => setSpan(null),
                      );
                    }}
                  >
                    {edit.selection && (
                      <div
                        className="native-selection"
                        style={{
                          left: edit.selection[0] * pixels,
                          width:
                            (edit.selection[1] - edit.selection[0]) * pixels,
                        }}
                      >
                        选区
                      </div>
                    )}
                    {edit.frozen.map((f, i) => (
                      <button
                        key={i}
                        className="native-freeze"
                        title={`${freezeLabels[f.group]} ${f.start.toFixed(3)}–${f.end.toFixed(3)} s · 右键解冻`}
                        style={{
                          left: f.start * pixels,
                          width: Math.max(4, (f.end - f.start) * pixels),
                          top: 2 + (i % 3) * 7,
                        }}
                        onContextMenu={(e) => {
                          e.preventDefault();
                          changeEdit({
                            frozen: edit.frozen.filter((_, j) => j !== i),
                          });
                        }}
                      >
                        {freezeLabels[f.group]}
                      </button>
                    ))}
                    {span && (
                      <div
                        className="native-selection draft"
                        style={{
                          left: span.start * pixels,
                          width: Math.max(2, (span.end - span.start) * pixels),
                        }}
                      />
                    )}
                    {!edit.selection && !edit.frozen.length && (
                      <span className="lane-empty-hint">
                        拖动设置重生成选区
                      </span>
                    )}
                  </div>
                </div>
              ),
            )}
          <div
            className="native-playhead"
            style={{ left: LABEL + time * pixels }}
          >
            <i aria-label="拖动光标线" onPointerDown={lineScrub} />
          </div>
        </div>
      </div>
      <div className="timeline-footer">
        <span>提示词 → 姿势约束 → 生成 → 编辑姿势并重新生成</span>
        <span>← / → 逐帧 · K 全身关键帧</span>
      </div>
      {menu && (
        <div
          className="context-menu timeline-context"
          style={{
            left: Math.min(menu.x, window.innerWidth - 235),
            top: Math.min(menu.y, window.innerHeight - 260),
          }}
          onPointerDown={(e) => e.stopPropagation()}
        >
          {menu.prompt !== undefined && (
            <>
              <button
                onClick={() => {
                  setEditingPrompt(menu.prompt!);
                  setMenu(null);
                }}
              >
                编辑提示词
              </button>
              <button
                onClick={() => {
                  run(() => update(deletePrompts(actor, selectedPrompts)));
                  selectPrompts([]);
                  setMenu(null);
                }}
              >
                删除选中提示词条带
              </button>
            </>
          )}
          {!menu.kind && (
            <>
              <button
                onClick={() => {
                  createPrompt();
                  setMenu(null);
                }}
              >
                新建提示词条带
              </button>
              <button
                onClick={() => {
                  createPrompt(menu.time, true);
                  setMenu(null);
                }}
              >
                在此处分段
              </button>
            </>
          )}
          <button
            onClick={() => {
              addKey(menu.kind || "poses", menu.time);
              setMenu(null);
            }}
          >
            在此创建{labels[menu.kind || "poses"]}
          </button>
          <button
            onClick={() => {
              patchView({ allCollapsed: true });
              setMenu(null);
            }}
          >
            折叠所有轨道
          </button>
        </div>
      )}
      {editingPrompt !== null && parts[editingPrompt] && (
        <div className="modal-backdrop">
          <div className="modal prompt-edit-dialog">
            <div className="panel-title">
              编辑提示词 · 第 {editingPrompt + 1} 段
              <button
                className="icon-button"
                aria-label="关闭提示词编辑"
                onClick={() => setEditingPrompt(null)}
              >
                <X size={16} />
              </button>
            </div>
            <div className="modal-body">
              <p className="help-text">
                条带与右侧面板同步保存到同一份提示词；可先创建空条带，再填写内容。
              </p>
              <textarea
                autoFocus
                aria-label="条带提示词"
                maxLength={2000}
                value={parts[editingPrompt].prompt}
                onChange={(e) => {
                  update(
                    editPrompts(
                      actor,
                      [...new Set([...selectedPrompts, editingPrompt])],
                      e.target.value,
                    ),
                  );
                }}
              />
              <button
                className="primary"
                onClick={() => setEditingPrompt(null)}
              >
                完成
              </button>
            </div>
          </div>
        </div>
      )}
    </section>
  );
}
