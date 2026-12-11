"""Copy project Kotlin sources into a separately checked out upstream app."""
import pathlib
import re
import shutil
import sys

root = pathlib.Path(__file__).resolve().parents[1]
upstream = pathlib.Path(sys.argv[1]).resolve()
app = upstream / "samples/CameraAccess/app"
if not (app / "build.gradle.kts").is_file():
    raise SystemExit("Expected official Meta CameraAccess checkout")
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

# Add dependencies required by our custom networking overlay.
build = app / "build.gradle.kts"
source = build.read_text()
if 'implementation("com.squareup.okhttp3:okhttp:4.12.0")' not in source:
    source = source.replace("dependencies {", 'dependencies {\n  implementation("com.squareup.okhttp3:okhttp:4.12.0")\n  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")', 1)
build.write_text(source)
