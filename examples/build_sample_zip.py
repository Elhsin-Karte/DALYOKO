"""Build examples/sample-deepseek-export.zip from examples/sample_export/.

Usage (from repository root):
    python examples/build_sample_zip.py

The zip is deterministic (fixed entry order and timestamps) and uses only Python's
standard library. A byte-identical copy is written to app/src/androidTest/assets/
so the instrumented test verifies the exact artifact referenced by README.md.
"""
import shutil
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SRC = HERE / "sample_export"
OUT = HERE / "sample-deepseek-export.zip"
TEST_ASSET = HERE.parent / "app" / "src" / "androidTest" / "assets" / "sample-deepseek-export.zip"


def main() -> None:
    files = sorted(p for p in SRC.rglob("*") if p.is_file())
    names = {p.relative_to(SRC).as_posix() for p in files}
    required = {"manifest.json", "chat_session_index.json", "chat_sessions/synthetic-chem-study-001.json", "chat_sessions/synthetic-study-plan-002.json"}
    missing = required - names
    if missing:
        raise SystemExit(f"missing sample files: {sorted(missing)}")

    with zipfile.ZipFile(OUT, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for p in files:
            arcname = p.relative_to(SRC).as_posix()
            info = zipfile.ZipInfo(arcname, date_time=(2026, 12, 28, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            zf.writestr(info, p.read_bytes())

    TEST_ASSET.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(OUT, TEST_ASSET)
    print(f"wrote {OUT} ({OUT.stat().st_size} bytes) and synced {TEST_ASSET}")


if __name__ == "__main__":
    main()
