"""Avoid the optional Habana check's shell pipeline during bitsandbytes import on Windows."""
from importlib.metadata import PackageNotFoundError, distribution
from pathlib import Path
import sys


EXPECTED_VERSION = "0.49.2"
FUNCTION_START = "def get_gaudi_sw_version():"
FUNCTION_END = "\n\nGAUDI_SW_VER ="
REPLACEMENT = '''def get_gaudi_sw_version():
    # Read distribution metadata directly instead of invoking a shell pipeline.
    from importlib.metadata import PackageNotFoundError, version as installed_version

    try:
        return version.parse(installed_version("habana-torch-plugin"))
    except PackageNotFoundError:
        return None
'''


def patch_source(source):
    if "Read distribution metadata directly instead of invoking a shell pipeline." in source:
        return source
    start = source.find(FUNCTION_START)
    end = source.find(FUNCTION_END, start)
    if start < 0 or end < 0:
        raise ValueError("Unexpected bitsandbytes utils.py layout; refusing to patch")
    return source[:start] + REPLACEMENT + source[end:]


def main():
    try:
        package = distribution("bitsandbytes")
    except PackageNotFoundError as error:
        print(f"bitsandbytes is not installed: {error}", file=sys.stderr)
        return 1
    if package.version != EXPECTED_VERSION:
        print(f"Expected bitsandbytes {EXPECTED_VERSION}, found {package.version}", file=sys.stderr)
        return 1

    path = Path(package.locate_file("bitsandbytes/backends/utils.py"))
    original = path.read_text(encoding="utf-8")
    patched = patch_source(original)
    if patched != original:
        path.write_text(patched, encoding="utf-8", newline="\n")
    print(f"bitsandbytes {package.version} Windows import compatibility ready")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
