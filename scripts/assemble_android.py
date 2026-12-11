"""Copy project Kotlin sources into a separately checked out upstream app."""
import pathlib
import re
import shutil
import sys

root = pathlib.Path(__file__).resolve().parents[1]
upstream = pathlib.Path(sys.argv[1]).resolve()
app = upstream / "samples/CameraAccess/app"
if not (app / "build.gradle.kts").is_file():
    raise SystemExit("Expected A11yGlass checkout")
for source in sorted((root / "android-overlay").glob("*.kt")):
    match = re.search(r"^package ([\w.]+)$", source.read_text(), re.M)
    if not match:
        raise SystemExit(f"Missing package: {source}")
    target = app / "src/main/java" / pathlib.Path(*match[1].split(".")) / source.name
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.exists() and target.read_bytes() != source.read_bytes():
        raise SystemExit(f"Refusing to overwrite upstream source: {target}")
    shutil.copyfile(source, target)
    print(target)
