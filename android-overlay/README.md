# Android integration overlay

Upstream A11yGlass source is under samples/CameraAccess, not repository root. Its LICENSE is BSD-3-Clause plus Meta developer terms (README incorrectly says MIT). Retain upstream LICENSE and NOTICE when importing.

MediaClient.kt is original Kotlin code intended for the existing app's network package. Copy into samples/CameraAccess/app/src/main/java/com/meta/wearable/dat/externalsampleapps/cameraaccess/network/ in a local upstream checkout. It uses existing OkHttp and coroutine dependencies. It requires an HTTPS base URL ending at the media service root and a runtime-provided token. Do not hardcode secrets. The server currently binds to localhost, so HTTPS deployment or a trusted development tunnel is still needed.

Verified upstream StreamViewModel uses Wearables.startStreamSession with HIGH quality at 24 FPS and exposes a private bitmap flow. Next wire an explicit photo-upload action to the captured photo or latest frame, using viewModelScope and surfacing errors. Do not enable upstream remote AI processors or microphone streaming by default.

This overlay is not yet wired into the app or compiled. It does not implement video, audio, pairing or Claude connectivity itself.
