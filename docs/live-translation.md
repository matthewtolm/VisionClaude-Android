# Live translation mode

Independent optional speech pipeline; Claude Code remains the sole general-purpose assistant. Provider selection is pending user approval and latency testing.

UX: explicit start/stop, source and target language selectors, optional automatic source detection, translated speech routed to glasses when supported by Android audio routing, original and translated captions, mute, and reverse-direction conversation mode. Default no recording or transcript retention. Explicit microphone permission and visible active indicator. Do not automatically enable recording or broadcasting.

Pipeline: capture timestamped PCM audio, streaming voice activity detection and speech recognition, incremental translation of stable phrases, streaming TTS with bounded playback queue. Never speak unstable partial hypotheses. Prevent translated playback from feeding recognition using available echo cancellation and audio routing; test actual glasses hardware. Cancel pending output on stop or language change. Avoid unbounded backlog; report degraded network or unsupported language rather than silently dropping meaning.

Target first translated audio within 1–2 seconds of a translatable phrase under favorable network and language conditions; this is an engineering target, not measured performance or guarantee. Measure end-to-end first audio latency p50/p95, sustained lag, translation accuracy and queue depth across language pairs and network conditions. Grammar differences may require waiting for additional words.

Evaluate on-device speech recognition/translation/TTS versus dedicated streaming cloud speech translation. Do not send audio to an external provider until explicitly configured. No new general-purpose LLM required. Actual microphone routing, simultaneous playback, supported languages, provider pricing and SDK compatibility must be verified. No implementation or hardware tests yet.
