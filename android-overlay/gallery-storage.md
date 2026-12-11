# Recording storage
Phone: publish finalized MP4 to MediaStore Movies/VisionClaude by default.
Server: retain remotely only.
Both: retain remotely and publish one local Gallery copy after verified download.
Use GalleryVideoSaver on Android 10+. Keep temporary source until publication succeeds; report failure and allow retry. Never publish incomplete MP4. Avoid duplicate exports on retry. Gallery visibility and cloud backup depend on installed apps and user settings. This helper does not download videos or wire recording settings yet; compile and device tests pending.
