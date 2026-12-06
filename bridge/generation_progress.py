"""Progress events describe measured work within a phase, never estimated job time."""
import json

SCHEMA = "bbs-kimodo-progress/1"
PHASES = {"waiting_gpu", "loading_model", "encoding_text", "preparing_conditions",
          "sampling", "postprocessing", "exporting", "candidate_failed"}


class GenerationProgress:
    def __init__(self, candidate=1, candidates=1, segments=1, emit=None, synchronize=None):
        self.candidate = candidate
        self.candidates = candidates
        self.segments = segments
        self.segment = 0
        self.emit = emit or (lambda event: print(json.dumps(event), flush=True))
        self.synchronize = synchronize or (lambda: None)

    def phase(self, phase, completed=0, total=0):
        detail = dict(schema=SCHEMA, candidate=self.candidate, candidates=self.candidates,
                      segment=self.segment, segments=self.segments, completed=completed, total=total)
        self.emit(dict(event="progress", phase=phase, progress=completed / total if total else None,
                       progress_detail=detail))

    def steps(self, iterable):
        self.segment += 1
        total = len(iterable) if hasattr(iterable, "__len__") else 0
        self.phase("sampling", 0, total)
        for completed, value in enumerate(iterable, 1):
            yield value
            # GPU execution is asynchronous. A yielded Python iteration alone does
            # not prove that the preceding denoising work has finished on-device.
            self.synchronize()
            self.phase("sampling", completed, total)
        self.phase("postprocessing")


def event_fields(event):
    """Optional protocol extension: reject incomplete events without losing the job."""
    if not isinstance(event, dict) or event.get("event") != "progress" or event.get("phase") not in PHASES:
        return None
    detail = event.get("progress_detail")
    if not isinstance(detail, dict) or detail.get("schema") != SCHEMA:
        return None
    keys = ("candidate", "candidates", "segment", "segments", "completed", "total")
    if any(type(detail.get(k)) is not int or detail[k] < 0 for k in keys):
        return None
    if not (1 <= detail["candidate"] <= detail["candidates"] <= 10
            and 0 <= detail["segment"] <= detail["segments"]
            and (not detail["total"] or detail["completed"] <= detail["total"])):
        return None
    total = detail["total"]
    return dict(phase=event["phase"], progress=detail["completed"] / total if total else None,
                progress_detail={"schema": SCHEMA, **{k: detail[k] for k in keys}})


def read_events(stream):
    """Incrementally tail complete lines; a half-written event is retried next poll."""
    latest = None
    while True:
        position = stream.tell()
        line = stream.readline()
        if not line:
            break
        if not line.endswith("\n"):
            stream.seek(position)
            break
        try:
            fields = event_fields(json.loads(line))
            if fields is not None:
                latest = fields
        except (ValueError, TypeError):
            pass
    return latest
