"""Discover editor exchange files across the entry points of one installation.

Custom export directories remain isolated. Historical directories are read in
place: IDs, source fingerprints and users' existing files are never rewritten.
"""
from pathlib import Path


def exchange_peers(directory, *, studio=False):
    directory = Path(directory).resolve()
    root = Path(__file__).resolve().parent.parent
    studio_dir = directory if studio else directory.parent
    standard = [root / "runtime/editor-exports", root / "bridge/editor_exports",
                root / "runtime/studio/legacy-exports", root / "runtime/studio/bbs-exports"]
    if studio:
        peers = [directory / "legacy-exports"]
        if directory == root / "runtime/studio":
            peers += standard
        return peers, [p / "imports" for p in peers if p.name != "bbs-exports"]
    if directory not in standard:
        # Studio may be launched with its own isolated data directory.
        if directory.name != "legacy-exports":
            return [], []
        return [studio_dir / "bbs-exports"], [studio_dir / "bbs-imports"]
    exports = [p for p in standard if p != directory]
    imports = [p / "imports" for p in standard if p.name != "bbs-exports" and p != directory]
    imports.append(root / "runtime/studio/bbs-imports")
    return exports, imports


def published_files(directories, filename):
    """Only completed manifests, sorted deterministically by publication time."""
    result = []
    import re
    for directory in dict.fromkeys(Path(p).resolve() for p in directories):
        if not directory.is_dir():
            continue
        for folder in directory.iterdir():
            if not re.fullmatch(r"[0-9a-f]{32}", folder.name):
                continue
            file = folder / filename
            try:
                stat = file.stat()
                result.append((stat.st_mtime_ns, str(file), stat.st_size))
            except OSError:
                continue
    return sorted(result, reverse=True)
