import { useEffect, useState } from "react";
import { getMotion } from "./api";
import { disposeObject, loadModel } from "./models";
import { autoMap, ModelRig, newProfile } from "./rig";
import { projects } from "./core";
import type { Actor, RigNode, RigProfile } from "./types";
import { RigPreview } from "./RigPreview";

export function RigEditor({
  actor,
  close,
  fail,
}: {
  actor: Actor;
  close: () => void;
  fail: (e: unknown) => void;
}) {
  const [nodes, setNodes] = useState<RigNode[]>([]),
    [names, setNames] = useState<string[]>([]);
  const [profile, setProfile] = useState<RigProfile>(() =>
    structuredClone(actor.rig || newProfile()),
  );
  const [filter, setFilter] = useState("");
  const [all, setAll] = useState(false);
  const [message, setMessage] = useState("");
  const [source, setSource] = useState("Hips");
  useEffect(() => {
    let active = true;
    loadModel(actor.model!)
      .then((model) => {
        const rig = new ModelRig(model);
        if (active) setNodes(rig.nodes);
        disposeObject(model);
      })
      .catch(fail);
    getMotion(null)
      .then((m) => {
        if (active) setNames(m.skeleton.names);
      })
      .catch(fail);
    return () => {
      active = false;
    };
  }, [actor.model]);
  const save = () => {
    const values = Object.values(profile.mapping).filter(Boolean);
    if (!profile.mapping.Hips) {
      setMessage("请先映射 Hips（骨盆／身体根骨骼）。");
      return;
    }
    if (new Set(values).size !== values.length) {
      setMessage("一个目标骨骼不能同时映射到多个源骨骼，请检查重复项。");
      return;
    }
    if (values.some((v) => !nodes.some((n) => n.id === v))) {
      setMessage("存在已失效的目标骨骼，请重新选择。");
      return;
    }
    projects.actor(actor.id, {
      rig: { ...profile, enabled: true },
      preview: true,
    });
    close();
  };
  const missing = ["LeftArm", "RightArm", "LeftLeg", "RightLeg", "Head"].filter(
    (n) => !profile.mapping[n],
  );
  return (
    <div className="modal-backdrop">
      <section className="modal rig-dialog">
        <div className="modal-heading">
          <div>
            <h2>骨架适配</h2>
            <p>
              {actor.name} · {nodes.length} 个目标骨骼 ·{" "}
              {Object.keys(profile.mapping).length} 个映射
            </p>
          </div>
          <button aria-label="关闭骨架适配" onClick={close}>
            ×
          </button>
        </div>
        <div className="rig-toolbar">
          <button
            disabled={!nodes.length}
            onClick={() => {
              setProfile((p) => ({ ...p, mapping: autoMap(nodes, names) }));
              setMessage(
                "已按骨骼名称与明确别名匹配；空白项请手动确认，尤其是肘、膝和辅助骨骼。",
              );
            }}
          >
            自动识别映射
          </button>
          <input
            aria-label="搜索骨骼映射"
            placeholder="搜索源骨骼或目标名称…"
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
          />
          <label className="check-row">
            <input
              type="checkbox"
              checked={all}
              onChange={(e) => setAll(e.target.checked)}
            />
            显示全部 77 关节
          </label>
        </div>
        <div className="rig-calibration">
          <label>
            模型朝向校准 / 度
            <input
              aria-label="适配朝向"
              type="number"
              step={90}
              value={profile.yaw}
              onChange={(e) =>
                setProfile((p) => ({ ...p, yaw: Number(e.target.value) }))
              }
            />
          </label>
          <label>
            根位移倍率
            <input
              aria-label="根位移倍率"
              type="number"
              min={0.01}
              max={100}
              step={0.1}
              value={profile.rootScale}
              onChange={(e) =>
                setProfile((p) => ({
                  ...p,
                  rootScale: Math.max(0.01, Number(e.target.value)),
                }))
              }
            />
          </label>
          <p>
            模型单位沿用导入文件；根位移按骨盆到腿部的比例换算。场景位置和缩放独立保存。
          </p>
        </div>
        <div className="rig-editor-body">
          <RigPreview
            actor={actor}
            profile={profile}
            source={source}
            all={all}
            fail={fail}
            pick={(kind, key) => {
              if (kind === "source") setSource(key);
              else {
                setProfile((p) => {
                  const mapping = { ...p.mapping };
                  for (const name of Object.keys(mapping))
                    if (mapping[name] === key) delete mapping[name];
                  mapping[source] = key;
                  return { ...p, mapping };
                });
                setMessage(
                  source +
                    " → " +
                    (nodes.find((n) => n.id === key)?.name || key),
                );
              }
            }}
          />
          <div className="rig-mappings">
            <div className="rig-columns">
              <span>Kimodo 源骨骼</span>
              <span>模型目标骨骼</span>
            </div>
            {names
              .filter(
                (n) =>
                  (all ||
                    !/Thumb|Index|Middle|Ring|Pinky|Eye|Jaw|End/.test(n)) &&
                  (!filter ||
                    (
                      n +
                      " " +
                      nodes.find((x) => x.id === profile.mapping[n])?.name
                    )
                      .toLowerCase()
                      .includes(filter.toLowerCase())),
              )
              .map((n) => (
                <label
                  className={"rig-mapping " + (source === n ? "selected" : "")}
                  key={n}
                  onClick={() => setSource(n)}
                >
                  <span>
                    <i className={profile.mapping[n] ? "mapped" : "unmapped"} />
                    {n}
                  </span>
                  <select
                    aria-label={"映射 " + n}
                    value={profile.mapping[n] || ""}
                    onChange={(e) =>
                      setProfile((p) => {
                        const mapping = { ...p.mapping };
                        if (e.target.value) mapping[n] = e.target.value;
                        else delete mapping[n];
                        return { ...p, mapping };
                      })
                    }
                  >
                    <option value="">不映射 · 保留模型原骨骼</option>
                    {nodes.map((node) => (
                      <option value={node.id} key={node.id}>
                        {node.name} · {node.id}
                      </option>
                    ))}
                  </select>
                </label>
              ))}
          </div>
        </div>
        <div className="rig-footer">
          <div>
            <p className="help-text">
              {missing.length
                ? "尚未映射：" +
                  missing.join("、") +
                  "。可保存部分适配，缺失肢体不会被驱动。"
                : "主要肢体已配置。保存后可直接应用动作并预览。"}
            </p>
            {message && <p role="status">{message}</p>}
          </div>
          <button
            disabled={
              !nodes.length ||
              !Number.isFinite(profile.yaw) ||
              !Number.isFinite(profile.rootScale)
            }
            onClick={save}
          >
            校验并保存适配
          </button>
        </div>
      </section>
    </div>
  );
}
