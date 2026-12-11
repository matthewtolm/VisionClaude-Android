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

# Migrate the pinned upstream dependency configuration to public Maven Central.
catalog = app.parent / "gradle/libs.versions.toml"
original = catalog.read_text()
updated, count = re.subn(r'^mwdat = "(?:0\.5\.0|1\.1\.1)"$', 'mwdat = "1.1.1"', original, flags=re.M)
if count != 1:
    raise SystemExit("Unexpected Meta SDK version catalog")
catalog.write_text(updated)
settings = app.parent / "settings.gradle.kts"
original = settings.read_text()
updated, count = re.subn(r'    maven \{\n      url = uri\("https://maven.pkg.github.com/facebook/meta-wearables-dat-android"\)\n      credentials \{\n[^}]*\}\n    \}\n', '', original)
if count != 1 and "maven.pkg.github.com" in original:
    raise SystemExit("Unexpected legacy Maven repository configuration")
settings.write_text(updated)

# SDK 1.1.1 requires at least JVM 11 for inline bytecode.
build = app / "build.gradle.kts"
source = build.read_text()
source = source.replace("JavaVersion.VERSION_1_8", "JavaVersion.VERSION_17")
source = source.replace('jvmTarget = "1.8"', 'jvmTarget = "17"')
build.write_text(source)

# SDK 1.1.1 registration and selector migration, preserving A11yGlass state.
wearables = app / "src/main/java/com/meta/wearable/dat/externalsampleapps/cameraaccess/wearables"
for name in ("WearablesUiState.kt", "WearablesViewModel.kt"):
    path = wearables / name
    source = path.read_text()
    source = source.replace("RegistrationState.Unavailable()", "RegistrationState.UNAVAILABLE")
    for old, new in (("Registered", "REGISTERED"), ("Registering", "REGISTERING"), ("Unregistering", "UNREGISTERING")):
        source = source.replace("is RegistrationState." + old, "== RegistrationState." + new)
    source = source.replace("deviceSelector.activeDevice(Wearables.devices)", "deviceSelector.activeDeviceFlow()")
    source = source.replace("val deviceSelector: DeviceSelector = AutoDeviceSelector()", "val deviceSelector: DeviceSelector by lazy { AutoDeviceSelector() }")
    path.write_text(source)

# Adapt mock-device APIs without replacing A11yGlass's debug UI.
mock = wearables.parent / "mockdevicekit"
for name in ("MockDeviceKitUiState.kt", "MockDeviceKitViewModel.kt"):
    path = mock / name
    source = path.read_text().replace("MockRaybanMeta", "MockGlasses")
    if name == "MockDeviceKitViewModel.kt":
        source = source.replace("import com.meta.wearable.dat.mockdevice.api.MockGlasses", "import com.meta.wearable.dat.mockdevice.api.MockGlasses\nimport com.meta.wearable.dat.mockdevice.api.GlassesModel")
        source = source.replace("val mockDevice = mockDeviceKit.pairRaybanMeta()", """mockDeviceKit.enable()
        val mockDevice = mockDeviceKit.pairGlasses(GlassesModel.RAYBAN_META).getOrNull()
            ?: error("Mock glasses pairing failed")""")
        source = source.replace(".getCameraKit()", ".services.camera")
    path.write_text(source)
