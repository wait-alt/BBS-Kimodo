import { modelFrameCount } from "./editing";
import type { Actor } from "./types";

export type PromptPart = { end: number; prompt: string };
export function promptParts(actor: Actor): PromptPart[] {
  return (
    actor.segments ??
    (actor.prompt.trim() ? [{ end: actor.duration, prompt: actor.prompt }] : [])
  );
}
export function editPrompts(
  actor: Actor,
  indices: number[],
  text: string,
): Partial<Actor> {
  const parts = promptParts(actor);
  if (!parts.length)
    return { prompt: text, segments: [{ end: actor.duration, prompt: text }] };
  const valid = indices.filter((i) => i >= 0 && i < parts.length);
  const selected = new Set(valid.length ? valid : [0]);
  const segments = parts.map((p, i) =>
    selected.has(i) ? { ...p, prompt: text } : p,
  );
  return { segments, prompt: segments[0].prompt };
}
export function promptLengths(actor: Actor, parts = promptParts(actor)) {
  const total = modelFrameCount(actor.duration);
  let previous = 0;
  return parts.map((part, i) => {
    const end = i === parts.length - 1 ? total : Math.round(part.end * 30) + 1;
    const size = end - previous;
    previous = end;
    return size;
  });
}
export function promptPatch(
  parts: PromptPart[],
  lengths: number[],
  duration: number,
): Partial<Actor> {
  let count = 0;
  const segments = parts.map((part, i) => {
    count += lengths[i];
    return {
      prompt: part.prompt,
      end: i === parts.length - 1 ? duration : (count - 1) / 30,
    };
  });
  return { segments, duration, prompt: segments[0]?.prompt || "" };
}
export function appendPrompt(actor: Actor): Partial<Actor> {
  const parts = promptParts(actor);
  if (parts.length >= 8) throw new Error("每个动作最多 8 段提示词");
  if (!parts.length)
    return { segments: [{ end: actor.duration, prompt: "" }], prompt: "" };
  if (promptLengths(actor).some((size) => size < 15))
    throw new Error(
      "多段提示词每段至少需要 15 帧，请先将当前短动作延长到至少 0.5 秒",
    );
  if (actor.edit?.frozen.length || actor.edit?.onlySelected)
    throw new Error("冻结期间不能延长动作，可在现有条带内分段，或先解冻再追加");
  const frames = modelFrameCount(actor.duration) + 60;
  if (frames > 1800) throw new Error("动作总时长不能超过 60 秒");
  return promptPatch(
    [...parts, { end: frames / 30, prompt: "" }],
    [...promptLengths(actor), 60],
    frames / 30,
  );
}
export function splitPrompt(
  actor: Actor,
  time: number,
): { patch: Partial<Actor>; index: number } {
  const parts = promptParts(actor),
    sizes = promptLengths(actor);
  if (parts.length >= 8) throw new Error("每个动作最多 8 段提示词");
  let before = 0;
  const frame = Math.round(time * 30) + 1;
  for (let i = 0; i < parts.length; i++) {
    if (frame > before && frame < before + sizes[i]) {
      const a = frame - before,
        b = sizes[i] - a;
      if (a < 15 || b < 15)
        throw new Error("分段位置两侧各需至少 15 帧，请将光标移离边缘");
      return {
        index: i + 1,
        patch: promptPatch(
          [
            ...parts.slice(0, i),
            parts[i],
            { ...parts[i] },
            ...parts.slice(i + 1),
          ],
          [...sizes.slice(0, i), a, b, ...sizes.slice(i + 1)],
          actor.duration,
        ),
      };
    }
    before += sizes[i];
  }
  throw new Error("请将光标放在提示词条带内部再分段");
}
export function reorderPrompt(
  actor: Actor,
  from: number,
  to: number,
): Partial<Actor> {
  const parts = [...promptParts(actor)],
    sizes = promptLengths(actor);
  const [part] = parts.splice(from, 1),
    [size] = sizes.splice(from, 1);
  parts.splice(to, 0, part);
  sizes.splice(to, 0, size);
  return promptPatch(parts, sizes, actor.duration);
}
export function resizePrompt(
  actor: Actor,
  index: number,
  time: number,
): Partial<Actor> {
  if (!Number.isFinite(time)) throw new Error("请输入有效的时间");
  const parts = promptParts(actor),
    sizes = promptLengths(actor);
  const before = sizes.slice(0, index).reduce((a, b) => a + b, 0);
  if (index < parts.length - 1) {
    const available = sizes[index] + sizes[index + 1];
    if (available < 30) throw new Error("相邻提示词两段合计需要至少 30 帧");
    sizes[index] = Math.min(
      available - 15,
      Math.max(15, Math.round(time * 30) + 1 - before),
    );
    sizes[index + 1] = available - sizes[index];
    return promptPatch(parts, sizes, actor.duration);
  }
  const edit = actor.edit;
  if (edit?.frozen.length || edit?.onlySelected) {
    throw new Error(
      "冻结或选区生成需要保持原动作总时长，请先解冻并关闭仅重生成选区",
    );
  }
  const lastKey = Math.max(
    0,
    ...(edit?.poses || []).map((k) => k.time),
    ...(edit?.roots || []).map((k) => k.time),
    ...(edit?.effectors || []).map((k) => k.time),
    ...(edit?.frozen || []).map((k) => k.end),
    edit?.selection?.[1] || 0,
  );
  const frames = Math.max(
    before + (parts.length > 1 ? 15 : 2),
    Math.ceil(lastKey * 30),
    modelFrameCount(Math.min(60, Math.max(0.05, time))),
  );
  sizes[index] = frames - before;
  return promptPatch(parts, sizes, frames / 30);
}
export function deletePrompts(actor: Actor, indices: number[]): Partial<Actor> {
  // Remove the selected descriptions. Their time is absorbed by the next surviving
  // segment (or the last one), leaving every constraint and the total duration intact.
  const parts = promptParts(actor).filter((_, i) => !indices.includes(i));
  if (!parts.length) return { segments: [], prompt: "" };
  parts[parts.length - 1] = { ...parts[parts.length - 1], end: actor.duration };
  return { segments: parts, prompt: parts[0]?.prompt || "" };
}

export function resizeDuration(actor: Actor, duration: number): Partial<Actor> {
  if (!Number.isFinite(duration) || duration < 0.05 || duration > 60)
    throw new Error("动作时长需要在 0.05～60 秒之间");
  const parts = promptParts(actor);
  const withPart = parts.length
    ? actor
    : { ...actor, segments: [{ end: actor.duration, prompt: "" }] };
  const patch = resizePrompt(withPart, Math.max(0, parts.length - 1), duration);
  if (modelFrameCount(patch.duration!) > modelFrameCount(duration))
    throw new Error("此时长会截断关键帧或提示词分段，请先调整对应标记");
  const edit = actor.edit;
  const lastTime = Math.max(
    0,
    ...(edit?.poses || []).map((k) => k.time),
    ...(edit?.roots || []).map((k) => k.time),
    ...(edit?.effectors || []).map((k) => k.time),
    edit?.selection?.[1] || 0,
  );
  if (duration < lastTime)
    throw new Error("此时长会截断关键帧或选区，请先调整对应标记");
  return parts.length
    ? {
        duration,
        segments: parts.map((p, i) =>
          i === parts.length - 1 ? { ...p, end: duration } : p,
        ),
      }
    : { duration };
}

export function generationPrompts(actor: Actor) {
  const fallback =
    "A person moves naturally and smoothly between the given poses.";
  const parts = promptParts(actor);
  const segments = parts.map((p) => ({
    ...p,
    prompt: p.prompt.trim() || fallback,
  }));
  if (segments.reduce((n, p) => n + p.prompt.length, 0) > 2000)
    throw new Error("全部提示词合计不能超过 2000 个字符");
  return {
    prompt: segments[0]?.prompt || actor.prompt.trim() || fallback,
    segments: segments.length > 1 ? segments : undefined,
  };
}
