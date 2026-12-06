import { useEffect, useRef, useState } from "react";
import { Euler, MathUtils, Quaternion } from "three";
import { api, getMotion } from "./api";
import { projects } from "./core";
import { jsonFile } from "./files";
import {
  deletePrompts,
  editPrompts,
  promptParts,
  resizePrompt,
  splitPrompt,
} from "./timeline";
import {
  emptyEdit,
  frameTime,
  poseWorld,
  samplePose,
  upsert,
  pendingEdit,
  splitPromptTime,
} from "./editing";
import type {
  Actor,
  EditState,
  FreezeGroup,
  Motion,
  PoseKey,
  Quat,
  Vec3,
} from "./types";

export const freezeLabels: Record<FreezeGroup, string> = {
  all: "全身",
  root: "根节点",
  torso: "躯干",
  head: "头颈",
  leftArm: "左臂及手指",
  rightArm: "右臂及手指",
  leftLeg: "左腿及脚",
  rightLeg: "右腿及脚",
};
export function EditingPanel({
  actor,
  time,
  joint,
  onJoint,
  kind,
  seek,
  fail,
}: {
  actor: Actor;
  time: number;
  joint: number | null;
  onJoint: (j: number | null, kind?: "pose" | "root") => void;
  kind: "pose" | "root";
  seek: (t: number) => void;
  fail: (e: unknown) => void;
}) {
  const [motion, setMotion] = useState<Motion | null>(null);
  const [group, setGroup] = useState<FreezeGroup>("all");
  const input = useRef<HTMLInputElement>(null);
  const edit = actor.edit || emptyEdit();
  const change = (patch: Partial<EditState>) =>
    projects.actor(actor.id, {
      edit: { ...edit, ...patch },
      ...(patch.poses || patch.roots || patch.denseRoot !== undefined
        ? { appliedEditClipId: undefined }
        : {}),
    });
  useEffect(() => {
    let active = true;
    setMotion(null);
    getMotion(actor.clipId)
      .then((m) => {
        if (active) setMotion(m);
      })
      .catch(fail);
    return () => {
      active = false;
    };
  }, [actor.clipId]);
  const t = frameTime(time, actor.duration);
  const pose = motion ? samplePose(motion, t, pendingEdit(actor)) : null;
  const savePose = (p: PoseKey) => {
    change({ poses: upsert(edit.poses, p) });
    seek(p.time);
  };
  const selection = edit.selection || [0, actor.duration];
  const axisInput = (
    label: string,
    values: number[],
    apply: (v: number[]) => void,
  ) => (
    <div className="edit-vector">
      <span>{label}</span>
      {values.map((v, i) => (
        <label key={i}>
          {"XYZ"[i]}
          <input
            aria-label={label + " " + "XYZ"[i]}
            type="number"
            step={label.includes("旋转") ? 1 : 0.01}
            value={Number(v.toFixed(3))}
            onChange={(e) => {
              if (
                e.target.value !== "" &&
                Number.isFinite(e.target.valueAsNumber)
              ) {
                const a = [...values];
                a[i] = e.target.valueAsNumber;
                apply(a);
              }
            }}
          />
        </label>
      ))}
    </div>
  );
  const euler =
    pose && joint !== null
      ? new Euler().setFromQuaternion(
          new Quaternion().fromArray(pose.rotations[joint]),
          "XYZ",
        )
      : null;
  return (
    <details className="edit-section" open>
      <input
        ref={input}
        type="file"
        accept=".json"
        hidden
        onChange={(e) => {
          const file = e.target.files?.[0];
          e.target.value = "";
          if (!file) return;
          const projectId = projects.project.id,
            actorId = actor.id,
            duration = actor.duration;
          void file
            .text()
            .then(async (text) => {
              const value = JSON.parse(text);
              if (
                value.schema !== "kimodo-studio-constraints/1" ||
                typeof value.duration !== "number" ||
                Math.abs(value.duration - duration) > 1e-6 ||
                value.edit?.schema !== "kimodo-studio-edit/1"
              )
                throw new Error(
                  "请选择同样时长的 Studio 约束 JSON；旧版约束文件请在完整旧版载入。",
                );
              const validated = await api<EditState>("/constraints/validate", {
                edit: value.edit,
                duration,
              });
              if (
                projects.project.id !== projectId ||
                projects.project.actors.find((a) => a.id === actorId)
                  ?.duration !== duration
              )
                throw new Error("工程或动作时长已变化，请重新载入约束");
              projects.actor(actorId, {
                edit: validated,
                appliedEditClipId: undefined,
              });
            })
            .catch(fail);
        }}
      />
      <summary>
        姿势与约束 <span>当前 {t.toFixed(3)} s</span>
      </summary>
      <label className="check-row">
        <input
          type="checkbox"
          checked={joint !== null}
          onChange={(e) => {
            onJoint(e.target.checked ? 0 : null);
            seek(t);
          }}
        />
        编辑骨骼 · 点击视口节点选择
      </label>
      {joint !== null && (
        <>
          <select
            aria-label="当前骨骼"
            value={joint}
            onChange={(e) => onJoint(Number(e.target.value))}
          >
            {motion?.skeleton.names.map((n, i) => (
              <option value={i} key={n}>
                {n}
              </option>
            ))}
          </select>
          <p className="help-text">
            根节点可平移，其余关节可旋转。拖动后保存当前全身姿势；再次生成可补齐过渡。
          </p>
          {pose &&
            euler &&
            kind === "pose" &&
            axisInput(
              "局部旋转 / 度",
              [euler.x, euler.y, euler.z].map(MathUtils.radToDeg),
              (v) => {
                const next = structuredClone(pose);
                next.rotations[joint] = new Quaternion()
                  .setFromEuler(
                    new Euler(...(v.map(MathUtils.degToRad) as Vec3), "XYZ"),
                  )
                  .toArray() as Quat;
                savePose(next);
              },
            )}
          {pose &&
            joint === 0 &&
            kind === "pose" &&
            axisInput("根位置 / 米", pose.position, (v) =>
              savePose({ ...pose, position: v as Vec3 }),
            )}
        </>
      )}
      <div className="button-pair">
        <button disabled={!pose} onClick={() => pose && savePose(pose)}>
          ＋ 全身关键帧
        </button>
        <button
          disabled={!pose}
          onClick={() => {
            if (pose) {
              change({
                roots: upsert(edit.roots, {
                  time: t,
                  position: [...pose.position],
                }),
              });
              seek(t);
              onJoint(0, "root");
            }
          }}
        >
          ＋ 水平根节点
        </button>
      </div>
      <div className="button-pair">
        <button
          onClick={() =>
            jsonFile(
              {
                schema: "kimodo-studio-constraints/1",
                duration: actor.duration,
                edit,
              },
              actor.name + "-constraints.json",
            )
          }
        >
          保存约束 JSON
        </button>
        <button onClick={() => input.current?.click()}>载入约束 JSON</button>
      </div>
      <label className="check-row">
        <input
          type="checkbox"
          checked={edit.denseRoot || false}
          onChange={(e) => change({ denseRoot: e.target.checked })}
        />
        根节点使用稠密路径（连接已有根关键帧）
      </label>
      <div className="constraint-list">
        {edit.poses.map((p, i) => (
          <div key={i}>
            <button
              onClick={() => {
                seek(p.time);
                onJoint(joint ?? 0);
              }}
            >
              ◆ 全身 {p.time.toFixed(3)} s
            </button>
            <button
              title="删除全身关键帧"
              onClick={() =>
                change({ poses: edit.poses.filter((_, j) => j !== i) })
              }
            >
              ×
            </button>
          </div>
        ))}
        {edit.roots.map((p, i) => (
          <div key={"r" + i}>
            <button
              onClick={() => {
                seek(p.time);
                onJoint(0, "root");
              }}
            >
              ◇ 根节点 {p.time.toFixed(3)} s
            </button>
            <button
              title="删除根节点"
              onClick={() =>
                change({ roots: edit.roots.filter((_, j) => j !== i) })
              }
            >
              ×
            </button>
          </div>
        ))}
      </div>
      {edit.roots
        .filter((p) => Math.abs(p.time - t) < 1e-5)
        .map((p) => (
          <div key={p.time}>
            {axisInput("水平根位置 / 米", p.position, (v) =>
              change({
                roots: upsert(edit.roots, { ...p, position: v as Vec3 }),
              }),
            )}
          </div>
        ))}
      <details>
        <summary>手脚位置约束</summary>
        <div className="button-pair">
          {["LeftHand", "RightHand", "LeftFoot", "RightFoot"].map((name, i) => (
            <button
              key={name}
              disabled={!pose || !motion}
              onClick={() => {
                if (pose && motion) {
                  const p = poseWorld(pose, motion).positions[
                    motion.skeleton.names.indexOf(name)
                  ].toArray() as Vec3;
                  change({
                    effectors: [
                      ...edit.effectors.filter(
                        (k) => k.joint !== name || Math.abs(k.time - t) > 1e-5,
                      ),
                      { time: t, joint: name, position: p },
                    ],
                  });
                  seek(t);
                }
              }}
            >
              {["左手", "右手", "左脚", "右脚"][i]} ＋
            </button>
          ))}
        </div>
        {edit.effectors.map((p, i) => (
          <div className="effector-key" key={i}>
            <div>
              <button onClick={() => seek(p.time)}>
                {p.joint} · {p.time.toFixed(3)} s
              </button>
              <button
                title="删除末端约束"
                onClick={() =>
                  change({
                    effectors: edit.effectors.filter((_, j) => j !== i),
                  })
                }
              >
                ×
              </button>
            </div>
            {axisInput("末端位置 / 米", p.position, (v) =>
              change({
                effectors: edit.effectors.map((k, j) =>
                  j === i ? { ...k, position: v as Vec3 } : k,
                ),
              }),
            )}
          </div>
        ))}
      </details>
      <details className="freeze-editor" open>
        <summary>冻结与选区</summary>
        <div className="field-grid">
          {selection.map((v, i) => (
            <label className="field" key={i}>
              <span>{i ? "结束 / 秒" : "开始 / 秒"}</span>
              <input
                aria-label={i ? "选区结束" : "选区开始"}
                type="number"
                min={0}
                max={actor.duration}
                step={0.05}
                value={v}
                onChange={(e) => {
                  if (e.target.value !== "") {
                    const s = [...selection] as [number, number];
                    s[i] = Math.max(
                      0,
                      Math.min(actor.duration, e.target.valueAsNumber),
                    );
                    change({ selection: s });
                  }
                }}
              />
            </label>
          ))}
        </div>
        <div className="button-pair">
          <button onClick={() => change({ selection: [t, selection[1]] })}>
            当前为起点
          </button>
          <button onClick={() => change({ selection: [selection[0], t] })}>
            当前为终点
          </button>
        </div>
        <label className="check-row">
          <input
            type="checkbox"
            checked={edit.onlySelected}
            onChange={(e) =>
              change({
                onlySelected: e.target.checked,
                selection: [...selection] as [number, number],
              })
            }
          />
          仅重生成选区内未冻结部分
        </label>
        <div className="button-pair">
          <select
            aria-label="冻结肢体"
            value={group}
            onChange={(e) => setGroup(e.target.value as FreezeGroup)}
          >
            {Object.entries(freezeLabels).map(([k, v]) => (
              <option key={k} value={k}>
                {v}
              </option>
            ))}
          </select>
          <button
            disabled={!actor.clipId || selection[0] > selection[1]}
            onClick={() =>
              change({
                frozen: [
                  ...edit.frozen,
                  { start: selection[0], end: selection[1], group },
                ],
              })
            }
          >
            冻结选区
          </button>
        </div>
        <p className="help-text">
          保留局部动作轨道，肢体仍随父级移动。接缝只在未冻结部分过渡。
        </p>
        {edit.frozen.map((f, i) => (
          <div className="frozen-item" key={i}>
            <span>
              {freezeLabels[f.group]} · {f.start.toFixed(2)}–{f.end.toFixed(2)}{" "}
              s
            </span>
            <button
              title="解冻区间"
              onClick={() =>
                change({ frozen: edit.frozen.filter((_, j) => j !== i) })
              }
            >
              解冻
            </button>
          </div>
        ))}
        <label className="field">
          <span>接缝过渡 / 帧</span>
          <input
            aria-label="接缝过渡帧数"
            type="number"
            min={0}
            max={30}
            value={edit.blendFrames}
            onChange={(e) =>
              change({
                blendFrames: Math.max(
                  0,
                  Math.min(30, Math.round(Number(e.target.value))),
                ),
              })
            }
          />
        </label>
        <button
          disabled={!edit.frozen.length}
          onClick={() => change({ frozen: [] })}
        >
          解冻全部
        </button>
      </details>
      <button
        className="subtle-button"
        disabled={
          !edit.poses.length && !edit.roots.length && !edit.effectors.length
        }
        onClick={() => {
          change({ poses: [], roots: [], effectors: [] });
          onJoint(null);
        }}
      >
        清除全部姿势约束
      </button>
    </details>
  );
}

export function PromptSegments({
  actor,
  apply,
  fail,
}: {
  actor: Actor;
  apply: (patch: Partial<Actor>) => void;
  fail: (error: unknown) => void;
}) {
  const parts = promptParts(actor);
  const split = parts.length
    ? splitPromptTime(actor.duration, parts.at(-2)?.end || 0, parts.at(-1)!.end)
    : null;
  const commit = (action: () => Partial<Actor>) => {
    try {
      apply(action());
    } catch (error) {
      fail(error);
    }
  };
  return (
    <details className="edit-section">
      <summary>
        分段提示词 <span>{parts.length} 段</span>
      </summary>
      <p className="help-text">
        这里与下方提示词条带同步。直接创建条带后再填写，或在光标处拆分同一动作。
      </p>
      {parts.map((s, i) => (
        <div className="prompt-segment" key={i}>
          <label>
            第 {i + 1} 段结束 / 秒
            <input
              aria-label={"提示词段 " + (i + 1) + " 结束"}
              type="number"
              step={1 / 30}
              min={0}
              max={actor.duration}
              value={Number(s.end.toFixed(6))}
              onChange={(e) =>
                commit(() => resizePrompt(actor, i, Number(e.target.value)))
              }
            />
          </label>
          <textarea
            aria-label={"提示词段 " + (i + 1)}
            value={s.prompt}
            maxLength={2000}
            onChange={(e) => apply(editPrompts(actor, [i], e.target.value))}
          />
          <button
            onClick={() => {
              apply(deletePrompts(actor, [i]));
            }}
          >
            删除此段
          </button>
        </div>
      ))}
      {parts.length > 0 && (
        <button
          disabled={parts.length >= 8 || split === null}
          onClick={() => {
            if (split === null) return;
            commit(() => splitPrompt(actor, split).patch);
          }}
        >
          拆分最后一段
        </button>
      )}
      <p className="help-text">
        每段至少约 0.5
        秒；最后一段结束时间须等于总时长。过渡帧数在高级生成参数中调整。
      </p>
    </details>
  );
}
