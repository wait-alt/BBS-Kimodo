import { useEffect, useState } from "react";
import { api } from "./api";
interface Status {
  ready: boolean;
  starting: boolean;
  url: string;
  error?: string;
}
export function LegacyWorkspace({ visible }: { visible: boolean }) {
  const [state, setState] = useState<Status | null>(null),
    [error, setError] = useState("");
  const [url, setUrl] = useState("");
  const [visited, setVisited] = useState(false);
  useEffect(() => {
    if (visible) setVisited(true);
  }, [visible]);
  useEffect(() => {
    if (!visited) return;
    let alive = true;
    const refresh = () =>
      api<Status>("/legacy")
        .then((s) => {
          if (alive) {
            setState(s);
            if (s.ready) setUrl(s.url);
          }
        })
        .catch((e) => {
          if (alive) setError(String(e));
        });
    void refresh();
    const timer = setInterval(refresh, 4000);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [visited]);
  if (!visited && !visible) return null;
  return (
    <section
      className="legacy-workspace"
      style={{ display: visible ? "flex" : "none" }}
    >
      <div className="legacy-banner">
        <div>
          <strong>原版 Kimodo · 完整功能工作区</strong>
          <span>
            保留原有模型选择、示例、三类约束、格式导出与设置。两个工作区的工程独立，使用
            NPZ 交换动作。
          </span>
        </div>
        <a
          href={url || "http://127.0.0.1:18080/"}
          target="_blank"
          rel="noreferrer"
        >
          独立窗口 ↗
        </a>
      </div>
      {url ? (
        <iframe title="完整旧版 Kimodo" src={url} allow="fullscreen" />
      ) : (
        <div className="legacy-empty">
          <h2>完整保留旧版编辑器</h2>
          <p>使用本机已有模型与原版功能，启动时不下载权重。</p>
          <button
            disabled={state?.starting}
            onClick={() => {
              setError("");
              api<Status>("/legacy/start", {})
                .then(setState)
                .catch((e) => setError(String(e)));
            }}
          >
            {state?.starting ? "正在启动旧版编辑器…" : "启动完整旧版"}
          </button>
          <p>{error || state?.error}</p>
        </div>
      )}
    </section>
  );
}
