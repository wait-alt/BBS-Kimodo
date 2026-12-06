"""Contiguous timed prompts for the native Kimodo multiprompt generator."""
import math
from timing import model_frames, frame_index


def validate_segments(data, duration, fps=30.):
    if data is None:
        return None
    if not isinstance(data, list) or not 1 <= len(data) <= 8:
        raise ValueError("Segments require 1..8 timed prompts")
    result, previous, previous_frame, chars = [], 0., 0, 0
    total = model_frames(duration, fps)
    for item in data:
        if not isinstance(item, dict) or set(item) != {"end", "prompt"}:
            raise ValueError("Segment requires end and prompt")
        end, prompt = item["end"], item["prompt"]
        if type(end) not in (int, float) or not math.isfinite(end) or not previous < end <= duration:
            raise ValueError("Segment end times must increase within duration")
        if not isinstance(prompt, str) or not prompt.strip():
            raise ValueError("Every segment requires a prompt")
        prompt = prompt.strip(); chars += len(prompt)
        if chars > 2000:
            raise ValueError("Segment prompts must total at most 2000 characters")
        frame = total if abs(end - duration) < 1e-8 else frame_index(end, duration, fps) + 1
        if frame - previous_frame < 15:
            raise ValueError("Each segment requires at least 15 generated frames")
        result.append({"end": float(end), "prompt": prompt})
        previous, previous_frame = end, frame
    if abs(previous - duration) > 1e-8:
        raise ValueError("Final segment must end at total duration")
    result[-1]["end"] = float(duration)
    return result


def model_schedule(prompt, duration, segments=None, fps=30.):
    segments = validate_segments(segments, duration, fps)
    if segments is None:
        return [prompt], [model_frames(duration, fps)]
    ends = [frame_index(s["end"], duration, fps) + 1 for s in segments]
    ends[-1] = model_frames(duration, fps)
    return [s["prompt"] for s in segments], [b - a for a, b in zip([0] + ends[:-1], ends)]
