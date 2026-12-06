"""Shared BBS-tick and Kimodo-model timing helpers.

The film editor is the source of truth for user-facing durations: one BBS tick
is 1/20 second. A request therefore lands on a whole BBS tick rather than on
the model's 30 FPS grid. Kimodo still samples its diffusion model at 30 FPS,
so model sample counts are rounded from the requested BBS duration and the
exporter retimes the result to the exact BBS endpoint.
"""
from __future__ import annotations

import math

TICKS_PER_SECOND = 20.0
MODEL_FPS = 30.0
MIN_TICKS = 1
MAX_TICKS = 3600 * int(TICKS_PER_SECOND)
MAX_MODEL_FRAMES = int(MAX_TICKS * MODEL_FPS / TICKS_PER_SECOND)


def is_tick_duration(duration: float, *, minimum_ticks: int = MIN_TICKS,
                     maximum_ticks: int = MAX_TICKS) -> bool:
    if type(duration) not in (int, float) or not math.isfinite(duration):
        return False
    ticks = duration * TICKS_PER_SECOND
    return (minimum_ticks <= ticks <= maximum_ticks
            and abs(ticks - round(ticks)) <= 1e-7)


def require_tick_duration(duration: float) -> int:
    if not is_tick_duration(duration):
        raise ValueError("duration must be a whole BBS tick (1 tick = 0.05 s; range 0.05..3600 s)")
    return int(round(duration * TICKS_PER_SECOND))


def model_frames(duration: float, fps: float = MODEL_FPS) -> int:
    """Return endpoint-inclusive model samples for a BBS-tick duration.

    The diffusion implementation needs at least two samples.  The final BBS
    duration is restored by endpoint retiming, so a 20-tick clip does not
    inherit a 30 FPS rounding error.
    """
    if not math.isfinite(duration) or duration <= 0 or not math.isfinite(fps) or fps <= 0:
        raise ValueError("Invalid motion duration or model FPS")
    frames = max(2, int(round(duration * fps)))
    if frames > MAX_MODEL_FRAMES:
        raise ValueError("Motion duration exceeds the 3600 second limit")
    return frames


def endpoint_fps(duration: float, frames: int, model_fps: float = MODEL_FPS) -> float:
    """Return an export rate whose final sample lands on the BBS endpoint.

    Kimodo predicts on its native 30 FPS grid, while BBS durations are whole
    20-tick intervals.  When those grids do not meet, keeping 30 FPS would
    move the exported last key away from the requested duration.  The sample
    values remain unchanged; only the exported time base is adjusted.
    """
    if not math.isfinite(duration) or duration <= 0 or type(frames) is not int or frames < 2:
        raise ValueError("Invalid endpoint timing")
    if not math.isfinite(model_fps) or model_fps <= 0:
        raise ValueError("Invalid model FPS")
    rate = (frames - 1) / duration
    if not math.isfinite(rate) or not 1 <= rate <= 120:
        raise ValueError("Requested duration cannot be represented by the exported frame rate")
    return float(rate)


def frame_index(seconds: float, duration: float, fps: float = MODEL_FPS) -> int:
    count = model_frames(duration, fps)
    return min(count - 1, max(0, int(math.floor(seconds * fps + 0.5))))
