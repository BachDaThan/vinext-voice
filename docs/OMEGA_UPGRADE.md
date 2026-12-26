# OMEGA upgrade — design notes & verification map

> **Lịch sử (10.x).** Tài liệu này ghi lại pass Omega của dòng 10.x: tên
> engine `Turbo`/`Nano` ở đây là tên cũ, đã nghỉ từ 11.0 và được thay
> bằng `vizipvoice` (ViZipVoice) + `piper-vi` (Piper-Vi). Đọc để hiểu
> *vì sao* các quyết định đó ra đời; trạng thái hiện tại nằm ở
> `README.md`, `docs/ANDROID_TTS.md` và `docs/ROUTER.md`.

Implements the OMEGA directive in three slices (PR1 UI, PR2 downloads,
PR3 engine/native), on top of the completed SpeechEngine
concurrency/cache/ORT cleanup. Architecture stays Kotlin + XML/Views +
RecyclerView; no Compose. Downloads still happen **only** on an explicit
tap, and the HuggingFace repo list in `EngineCatalog.kt` is unchanged.

## Engine & native core (`android/app/src/main/cpp`, PR3)

The ViNext voice SDK v10.6 (MIT, `VINEXT_LICENSE.txt`) is vendored
verbatim under `cpp/targets/voice_sdk`, `cpp/ai_train`, `cpp/security`,
with one hand-written JNI bridge (`cpp/vinext_jni.c`, library
`libvinext_voice_sdk.so`, 16 KB page-size aligned). It is compiled
**only** under `-PwithNativeCore` (CMake in `cpp/CMakeLists.txt`); the
plain flavor keeps zero native code and every Kotlin entry point falls
back to the pure-Kotlin implementation when the library is absent.

| Module | Options compared | Chosen |
|---|---|---|
| Sentence slicing for >2000-char chapters | (1) Kotlin regex over the whole chapter — big intermediates, GC churn; (2) native SDK normalizer first pass, digit-bearing slices rejected back to the Kotlin pipeline; (3) chunk at fixed 120 chars — cuts words/numbers | 2 (Phe Cộng Sinh): one bounded native pass, Kotlin parity pipeline stays authoritative where numbers appear |
| Voice FX streaming | (1) offline whole-chunk colour — coloured voices wait for the full chunk; (2) stateful per-piece processors (Kotlin twin + C kernels) — state carried across 100 ms blocks; (3) native-only FX — C tone stage is a lowpass, cannot do the RBJ shelf | 2 (Cộng Sinh) with a parity guard: Kotlin processor is bit-identical to offline for shelf/reverb and block-invariant, native used for reverb/radio-only seeds; radio keeps a causal tanh drive with fixed ceiling instead of offline peak norm. Colour is still applied per finished chunk (with the offline peak gain) rather than per decoded piece: per-piece emission cannot reproduce the whole-chunk peak gain when a chunk would clip, and the repo's byte-parity tests (first render ≡ cache render ≡ offline colour) are the stronger contract |
| Governor | (1) HeatGuard thresholds only — bang-bang around 39 °C; (2) PID (kp .045/ki .008/kd .0005, target 39 °C, clamped integral/derivative, battery caps) ported from `vxs_governor.c`; (3) fixed (temp, battery) table — 40+ cells to sync Kotlin↔C | 2 (Phe Tối Giản + Pháo Đài): shared native PID when present, Kotlin port otherwise; invalid sensor data fails closed to 1 thread / 1 s cooldown, governor may only narrow `AdaptiveThreading` |
| Download resume | (1) restart on any failure — pays full price on flaky links; (2) `.part` + HTTP Range (206 append w/ `Content-Range` start check, 200 restart, 416 delete+restart ≤3) + seeded whole-file SHA-256 + atomic rename; (3) chunked block store — resumable but a second source of truth | 2 (Pháo Đài): fail-closed — short files keep `.part`, over-long or SHA-mismatched files are deleted, rename only after verification |
| Prefetch | (1) no cross-utterance lookahead — every QUEUE_ADD pays first-chunk latency; (2) bounded replay buffer (≤2 utterances, ≤16 MB) rendered on `vinext-prefetch`, generation-cancelled; (3) unbounded queue — memory risk on long chapters | 2 (Bành Trướng có kỷ luật): hard bounds, instant invalidation on `onStop()`/QUEUE_FLUSH |
| AutoCasting | (1) heuristics in the engine loop; (2) dedicated router (native + stateful Kotlin mirror) with same-engine/same-language voice pools; (3) model-side speaker tags only | 2 (Cộng Sinh): `"` dialogue, `(...)` thought, `[Hệ thống]` system; acting tags `[cười]` stay narration; engine fallback re-plans plainly instead of casting across engines |
| Tone colour | (1) whole-chunk offline STFT transfer; (2) same, gated by a validated 3–8 s WAV reference (mono/stereo, resampled, clamped, fail-loud) | 2: the clip is user-picked in Settings and validated by `AnimeToneColor` before any utterance uses it |

Cross-utterance prefetch lives in `SpeechEngine.prefetch()/replay()` and
is driven by `VinextVoiceService`'s delivery thread: binder threads
enqueue immutable request snapshots, audio is delivered strictly in
order, and `cancelAll()` (onStop/QUEUE_FLUSH) bumps the generation,
drops the buffer and calls ORT `terminate()` on the active engines.

## UI (PR1)

* All filters (quick chips, region, style, pack) moved into
  `VoiceFilterSheet` (BottomSheet) behind the **Filter** button, which
  shows the active-condition count badge (`Lọc (n)`). Quick modes
  (Turbo/Nano/Battery Saver) moved to the Setup page.
* Voice cards gain an engine badge (Nano/Turbo/Kokoro), a pack badge,
  and a deterministic genre-led avatar disc (90 presets + pack variants).
* The mini player slides up only during preview playback: waveform bars
  are real PCM peaks (`AmplitudeBuckets` fed from `AudioTrackSink`),
  and the TTFA badge is shown only while measuring or with a real
  measurement — never a fabricated number.

## Downloads (PR2)

`ModelDownloadWorker` (WorkManager, CONNECTED constraint, exponential
backoff, foreground progress notification) wraps
`SpeechEngine.downloadBlocking` → `ModelStore` Range resume. Transient
failures retry (bounded); cancellation deletes the package. Nothing
enqueues except the download buttons in `MainActivity`.

## Verification — what ran where (honest split)

**Host-verified in this sandbox (gcc/python):**

* `scripts/host_test_voice_sdk.sh` — SDK builds `-Werror` clean, JNI
  compiles against the stub ABI, C harness ALL PASS (FX whole-buffer vs
  2400-sample blocks: 0.0 LSB over 26,048 samples; router kinds mask;
  governor fail-closed cases).
* Python parity suite: 132 tests green (unchanged by this work).

**JVM unit tests (CI `testPlainDebugUnitTest`; written here, green
expected — this sandbox has no JDK):**

* `ThermalGovernorTest` — hand-computed PID vectors (39/43/46 °C,
  battery <20/<10 %, invalid readings, integral clamp).
* `ModelStoreRangeTest` — real socket server: 206 resume, 200 restart,
  416 restart, lying Content-Range, mid-body drop + resume, bit-flip
  fail-closed (never renamed, poisoned `.part` deleted).
* `StreamingVoiceFxTest` — shelf/reverb bit-identical to offline colour
  and block-size invariant; radio block-invariant + bounded; NaN-safe.
* `NarrativeRouterTest` — segmentation, tiling property, character
  persistence, `voiceFor` pool rules.
* `AnimeToneColorTest` — WAV decode/downmix/resample/clamp/rejection.
* `PrefetchEngineTest` — prefetch replay without model touch,
  cancel+terminate during prefetch and live speech, 12k-char
  no-terminator chapter, rapid chapter switching, weird input,
  auto-cast voice switching.
* `PcmLevelsTest`, `OmegaUiLogicTest` — waveform ring math, filter
  badge, card badges/avatar.

**Needs a device/emulator (not claimed as verified):**

* Gradle assemble/lint and the `-PwithNativeCore` NDK build.
* Real TTFA/waveform behaviour, thermal behaviour under load
  (Black-Swan #3 audio-break check), WorkManager foreground-service
  behaviour across OEMs, Doze/background reading.
* 16 KB page-size execution on a compatible device/emulator image.

## Field fixes from Galaxy A71 logcat (2026-12-25)

Device testing of the native-core build surfaced four issues, all fixed:

1. **Bundle param spam** — `bundle.getString()` logged a ClassCastException
   per key per utterance (`rate`/`pitch` are Integers, `audioAttributes` an
   AudioAttributes object). `VinextVoiceService` now reads params
   type-checked via `bundle.get()` (`stringParams`): Strings pass, Numbers
   render decimal, everything else is skipped.
2. **728 ms monitor contention on stop** — `OrtSupport.Session.terminateActive`
   was `@Synchronized` on the same monitor `run()` holds for the whole
   inference, so a Binder-thread cancel waited for the in-flight run. The
   terminate action is now published through a lock-free `ActiveRunGate`
   (AtomicReference); `terminateActive()` no longer touches the run monitor.
3. **Slow first piece for nano** — nano synthesizes a whole chunk before its
   first sample, so a 140-char first chunk cost 3–7 s (`firstPieceMs`) and
   21 s TTFA with AudioTrack underruns on per-sentence reader requests. The
   first chunk is now cut at a clause boundary into a 40–80-char lead piece.
4. **CI device-trial APK lacked the native core** — new `apk-native-core`
   job builds with `-PwithNativeCore` + NDK/CMake and fails unless
   `lib/arm64-v8a/libvinext_voice_sdk.so` is inside the APK. The plain
   flavor's JVM tests are untouched.

## Release-build follow-ups (2026-12-25, from the published release APK)

Installed `ViNext-Voice-release.apk` from GitHub Releases on the Galaxy A71
confirmed the Bundle/contamination fixes are gone, but exposed three more:

1. **Release APK lacked the native core** — the `release-apk` job built
   `assemblePlainRelease` without `-PwithNativeCore`, so the published APK
   still logged `dlopen failed`. The job now installs NDK 26.1.10909125 +
   CMake 3.22.1, builds with `-PwithNativeCore`, and fails if
   `lib/arm64-v8a/libvinext_voice_sdk.so` is absent. The PR-time
   `apk-native-core` job additionally builds the minified release variant
   and asserts the `.so` plus JNI markers (`NativeVoiceCore`, native method
   names, loadLibrary string) survive R8 in dex; ProGuard gained generic
   `-keepclasseswithmembernames { native <methods>; }` covers.
2. **Comma-free sentences kept whole first chunks** — the nano first-piece
   splitter only cut at punctuation, so a long comma-free sentence still
   cost 16–21 s `firstPieceMs`. Clause punctuation is still preferred
   (35–65 chars); otherwise the lead piece is force-cut at the word
   boundary nearest 45 chars within 40–55.
3. **Nano thread oversubscription + no XNNPACK** — nano used the generic
   cores/2 budget (4 intra-op threads on the A71's 2xA76+6xA55), spilling
   onto little cores. `AdaptiveThreading.nanoThreadsFor` caps nano at 2
   threads on 8+ core phones (governor narrowing unchanged), wired via
   `DeviceState.nanoThreads`. Nano sessions also opt into XNNPACK
   (`useXnnpack = true`): provider fallback XNNPACK -> NNAPI -> CPU exists,
   CPU already forces `ALL_OPT`, and desktop JVM parity stays on CPU
   (no arm64 ABI there). On-device speed still needs device confirmation.

## Black-Swan mapping

| # | Scenario | Covered by |
|---|---|---|
| 1 | Mid-download drop, 200/416 surprises, 1-bit flip | `ModelStoreRangeTest` (JVM, real sockets) |
| 2 | 10k+ char chapter w/o periods, rapid chapter switching, onStop during ORT run | `PrefetchEngineTest` (JVM, fake graphs; real ORT terminate needs a device) |
| 3 | >40 °C / battery <15 % | `ThermalGovernorTest` vectors (JVM); on-device audio-break check still owed |
| 4 | Emoji/control chars/empty input, rapid sheet open-close during playback | `PrefetchEngineTest.weirdInputNeverCrashesNorHangs`, `NarrativeRouterTest` edge cases (JVM); sheet/waveform interaction needs a device |
