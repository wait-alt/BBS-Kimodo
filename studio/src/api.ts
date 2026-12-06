import type { Motion } from "./types";

export class ApiError extends Error {
  constructor(
    message: string,
    public status: number,
  ) {
    super(message);
  }
}

export async function api<T>(path: string, data?: unknown): Promise<T> {
  const response = await fetch(
    "/api" + path,
    data === undefined
      ? {}
      : {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(data),
        },
  );
  const value = await response.json();
  if (!response.ok)
    throw new ApiError(
      value.error || `请求失败：${response.status}`,
      response.status,
    );
  return value;
}

export async function upload<T>(path: string, file: File): Promise<T> {
  const response = await fetch(
    "/api" +
      path +
      (path.includes("?") ? "&" : "?") +
      "name=" +
      encodeURIComponent(file.name),
    {
      method: "POST",
      body: file,
      headers: { "Content-Type": "application/octet-stream" },
    },
  );
  const value = await response.json();
  if (!response.ok) throw new Error(value.error || "导入失败");
  return value;
}

export function decodeMotion(buffer: ArrayBuffer): Motion {
  const size = new DataView(buffer).getUint32(0, true);
  const header = JSON.parse(
    new TextDecoder().decode(new Uint8Array(buffer, 4, size)),
  );
  if (
    header.schema !== "kimodo-studio-motion/1" ||
    header.stride !== 7 ||
    header.joints !== 77 ||
    size % 4
  ) {
    throw new Error("不支持的动作数据格式");
  }
  const samples = new Float32Array(buffer, size + 4);
  if (samples.length !== header.frames * header.joints * 7)
    throw new Error("动作文件不完整");
  return { ...header, samples };
}

const motionCache = new Map<string, Promise<Motion>>();
export function getMotion(id: string | null): Promise<Motion> {
  const key = id || "reference";
  let request = motionCache.get(key);
  if (!request) {
    request = fetch(id ? "/api/motions/" + id : "/api/reference")
      .then(async (response) => {
        if (!response.ok) throw new Error("动作无法加载，请检查服务和动作库");
        return decodeMotion(await response.arrayBuffer());
      })
      .catch((error) => {
        motionCache.delete(key);
        throw error;
      });
    motionCache.set(key, request);
    if (motionCache.size > 24)
      motionCache.delete(motionCache.keys().next().value!);
  }
  return request;
}
