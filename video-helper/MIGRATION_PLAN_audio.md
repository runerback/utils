# Migration Plan: Audio Split + Audio Sync

Source: `D:\Projects\utils_audiohelper` branch `audio_spliter`, two commits:

- `c708cd9` "audio spliter" — Audio Split feature (server-heavy)
- `c238e10` "add Audio sync feature" — Audio Sync feature

Target: this repo (`D:\Projects\utils-vid-helper-2\video-helper`), which split the old
all-in-one python server into `server/` (FastAPI) + clients (`server/static/` web client,
`android/` Kotlin Compose app).

Scope confirmed with user: migrate **server + web static client + Android client**.

---

## 1. What the two commits contain

### c708cd9 "audio spliter"

- `app/audio_split.py` (new, 487 lines) — `AudioSplitService`:
  - ffmpeg audio extraction (`extract_audio`, 44.1 kHz stereo PCM wav into work dir)
  - vocal separation, two backends:
    - Demucs (`htdemucs`) via subprocess
    - BS-RoFormer via `audio-separator` package (`model_bs_roformer_ep_317_sdr_12.9755.ckpt`)
    - progress parsing from subprocess output, cancellation via `CancelCheck`, per-backend
      vocals stem cache (`{project_id}_vocals_{backend}.wav` in work dir)
  - silero-vad vocal clip detection (`VAD_SAMPLE_RATE = 16000`), merge gap
  - low-RMS long-clip splitting (`compute_rms_curve`, `split_long_clips`,
    `MIN_VOCAL_CLIP_SECONDS = 0.3`)
  - beat snapping (`snap_boundaries_to_beats`, librosa)
  - per-clip WAV export of the original mix audio into exports dir
  - heavy deps are **lazy-imported** (`import_module`), so the server starts and tests run
    without torch/demucs/etc installed
  - constants: `AUDIO_SAMPLE_RATE = 44100`, `VAD_SAMPLE_RATE = 16000`,
    `RMS_WINDOW_SECONDS = 0.05`, `RMS_HOP_SECONDS = 0.025`
  - pure helper functions used by tests: `compute_rms_curve`, `merge_segments`,
    `split_long_clips`, `snap_boundaries_to_beats`
  - exception: `AudioSplitCancelled`
  - constructor: `AudioSplitService(ffmpeg_service, work_dir, exports_dir, python_bin=None)`
    — uses `ffmpeg_service.ffmpeg_bin` and `ffmpeg_service.run(command)`; both exist in the
    new server's `FFmpegService`
- `app/audio_jobs.py` (new, 164 lines) — `AudioJobManager`:
  - daemon-thread jobs (own threads, NOT the new server's `JobRunner`) with
    `threading.Event` cancellation and stage-weighted progress:
    `extract 0-5, separate 5-55, vad 55-65, split 65-75, beats 75-85, export 85-100`
  - one active job per project (`_active_by_project`)
  - persists results to `projects/{project_id}_audio.json`
  - API: `start(project_id, settings)`, `status(project_id, job_id)`,
    `cancel(project_id, job_id)`, `latest_result(project_id)`
  - rejects projects whose metadata has no audio stream
- `app/schemas.py` additions:
  - `AudioSplitBackend = Literal["demucs", "roformer"]`
  - `AudioSplitStage = Literal["extract", "separate", "vad", "split", "beats", "export"]`
  - `AudioJobStatusValue = Literal["queued", "running", "done", "error", "cancelled"]`
  - `AudioSplitSettings` (backend, max_clip_length=15, min_clip_length=8,
    vad_merge_gap=0.5, vad_threshold=0.5, beat_snap_enabled=True, beat_snap_tolerance=0.4;
    validator: min <= max)
  - `AudioClipResult` (index, start, end, output_url, output_path?, output_size_bytes?)
  - `AudioSplitResult` (project_id, clips)
  - `AudioSplitJobStartResponse` (project_id, job_id, status)
  - `AudioSplitJobStatus` (project_id, job_id, status, stage?, progress 0-100, message,
    error?, clips)
- `app/main.py` additions — 4 endpoints:
  - `POST /api/projects/{project_id}/audio-split/jobs` → `AudioSplitJobStartResponse`
  - `GET /api/projects/{project_id}/audio-split/jobs/{job_id}` → `AudioSplitJobStatus`
  - `POST /api/projects/{project_id}/audio-split/jobs/{job_id}/cancel` → `AudioSplitJobStatus`
  - `GET /api/projects/{project_id}/audio-split/result` → `AudioSplitResult`
  - wiring after `scene_detection`:
    `audio_split_service = AudioSplitService(ffmpeg, storage.work, storage.exports)`
    `audio_jobs = AudioJobManager(audio_split_service, storage)`
- `requirements.txt` additions:
  `torch>=2.2, torchaudio>=2.2, demucs>=4.0.1, audio-separator>=0.30, silero-vad>=5.1,
  librosa>=0.10, soundfile>=0.12`
- `tests/test_audio_split.py` (new, 302 lines) — unittest, numpy only; tests
  `compute_rms_curve`, `merge_segments`, `split_long_clips`, `snap_boundaries_to_beats`
- Web UI: Audio Split tab (backend select, beat-snap checkbox, max/min clip length,
  VAD merge gap, start/cancel buttons, progress bar, status line, clips list with
  `<audio>` players and download links); job polling every 1 s; loads previous result
  on project load.

### c238e10 "add Audio sync feature"

- `app/schemas.py`:
  - `AudioSyncState(offset: float = 0.0, ge=-60, le=60)`
  - `EditState.audio_sync: AudioSyncState = Field(default_factory=AudioSyncState)`
- `app/ffmpeg.py`:
  - new `_audio_sync_filters(state, window_duration) -> list[str]`:
    - `|offset| <= _SEGMENT_EPSILON` → `[]`
    - positive → `[f"adelay={offset*1000}:all=1", f"atrim=0:{window_duration}"]`
      (numbers via `_format_filter_number`)
    - negative → `[f"atrim=start={abs(offset)}", "asetpts=PTS-STARTPTS"]`
  - `_audio_segment_options`: append `*_audio_sync_filters(state, (segment_end - segment_start) / state.speed)`
    after `_tempo_filters`
  - freeze-frame filter complex: rename concat output to `[concat_audio]`, then apply
    sync filters over window `(trim_end - trim_start) / state.speed + silence_duration`;
    if no sync filters, replace `[concat_audio]` back with `[audio]`
- Web UI: Audio Sync tab (range slider ±5 s step 0.01, number input ±60 s, nudge buttons
  ±0.1/±0.5/±1 s, reset button); `MAX_AUDIO_SYNC_OFFSET = 60`,
  `AUDIO_SYNC_SLIDER_RANGE = 5`; state wired into save/load/apply; README bullet.

---

## 2. Target compatibility (verified)

- `server/app/storage.py` is **byte-identical** to the old repo's — `AudioJobManager`
  works unchanged.
- `server/app/ffmpeg.py` matches the old pre-feature version (same methods, no
  `_audio_sync_filters`) — the c238e10 patch applies nearly verbatim. `ffmpeg_bin` attr
  and `run()` method exist (needed by `audio_split.py`).
- `server/app/schemas.py` matches the old pre-feature version — both commits' schema
  additions apply verbatim (`model_validator` already imported).
- `server/app/main.py` differences vs old (do not block the port):
  - `TokenAuthMiddleware` — new endpoints inherit auth automatically
  - CLI-configurable dirs (`--export-path` etc.) — wire audio services after `storage`
    is constructed, same as `scene_detection`
  - generic `JobRunner` (`jobs.py`, `/api/projects/{id}/jobs/*`) — **do not** force
    audio jobs into it; `AudioJobManager` needs cancellation + stage progress, keep it
    as its own threaded manager exactly like the source
- Neither `server/static/app.js` nor the Android client contain any audio features yet.

---

## 3. Work plan

### Phase 1 — Server (`server/`)

1. Copy `app/audio_split.py` → `server/app/audio_split.py` (verbatim).
2. Copy `app/audio_jobs.py` → `server/app/audio_jobs.py` (verbatim).
3. `server/app/schemas.py` — add (both commits, see section 1):
   `AudioSyncState`, `EditState.audio_sync`, `AudioSplitBackend`, `AudioSplitStage`,
   `AudioJobStatusValue`, `AudioSplitSettings`, `AudioClipResult`, `AudioSplitResult`,
   `AudioSplitJobStartResponse`, `AudioSplitJobStatus`.
4. `server/app/ffmpeg.py` — apply the audio-sync patch: `_audio_sync_filters` method
   (place before `_audio_segment_options`, as in source), hook into
   `_audio_segment_options` after `_tempo_filters`, and the freeze-frame concat
   `[concat_audio]` → sync filters → `[audio]` change.
5. `server/app/main.py`:
   - import `AudioJobManager`, `AudioSplitService`, and the new schemas
   - wire `audio_split_service` + `audio_jobs` right after `scene_detection`
   - add the 4 endpoints after the GIF export endpoint (as in source), using the
     existing `_logged_http_exception` pattern (404 on FileNotFoundError, 400 on
     ValueError/OSError)
6. `server/requirements.txt` — append the 7 heavy deps.
7. `server/tests/test_audio_split.py` — copy verbatim (numpy-only, no heavy deps).
8. `server/README.md` (and/or root README) — port from source README:
   - Audio Split section (backends, ~3 GB deps, CUDA torch install instructions,
     64-bit Python requirement, background jobs note)
   - audio-sync feature bullet
   - the 4 new API endpoints in the endpoint list

### Phase 2 — Web static client (`server/static/`)

Port from old repo's `video-helper/static/`, adapted to the new client's current
structure (verify the tab/panel mechanism matches — both derive from the same codebase):

- `index.html`:
  - Audio Sync tab button + panel (from c238e10): offset slider ±5, number input ±60,
    nudge buttons, reset, hint paragraphs
  - Audio Split tab button + panel (from c708cd9): backend select, beat-snap checkbox,
    max/min clip, merge gap, start/cancel, progress, status, clips list container
- `app.js`:
  - Audio sync: `MAX_AUDIO_SYNC_OFFSET`, `AUDIO_SYNC_SLIDER_RANGE`,
    `DEFAULT_AUDIO_SYNC`, `normalizeAudioSyncConfig`, `updateAudioSyncUI`,
    `setAudioSyncOffset`, `syncAudioSyncFromInputs`; state defaults; element refs;
    wiring in `normalizeEditState`, `setProjectFromPayload`, `saveState`; event
    listeners
  - Audio split: `AUDIO_STAGE_LABELS`, `setAudioSplitStatus`, `setAudioSplitRunning`,
    `formatClipTime`, `formatBytes`, `renderAudioSplitClips`, `stopAudioJobPolling`,
    `pollAudioJob`, `startAudioSplit`, `cancelAudioSplit`, `loadAudioSplitResult`;
    state fields `audioJobId`/`audioJobTimer`; element refs; call in
    `setProjectFromPayload`; start/cancel listeners
- `styles.css`: `.audio-split-clips` block, `.audio-split-clip*`, `#audioSplitProgress`.

### Phase 3 — Android client (`android/`)

1. `data/api/Dtos.kt`:
   - `AudioSyncStateDto(offset: Double)` + `@SerialName("audio_sync")` field in
     `EditStateDto`
   - audio-split DTOs mirroring server schemas: `AudioSplitSettingsDto`,
     `AudioClipResultDto`, `AudioSplitResultDto`, `AudioSplitJobStartResponseDto`,
     `AudioSplitJobStatusDto`
2. `data/api/VideoHelperApi.kt`:
   - `startAudioSplit(projectId, settings)`, `getAudioSplitJob(projectId, jobId)`,
     `cancelAudioSplitJob(projectId, jobId)`, `getAudioSplitResult(projectId)`
   - clip playback/download URL helper (use existing `mediaUrl` pattern; clips are
     served under `/exports/`)
3. `ui/editor/EditorViewModel.kt`:
   - include `audio_sync` in edit state save/load
   - audio-split job state machine with coroutine polling (~1 s), cancel, load previous
     result on project open
4. `ui/editor/EditorScreen.kt`:
   - Audio Sync panel: slider + numeric field + nudge buttons + reset (same UX as web)
   - Audio Split panel: backend dropdown (Demucs / BS-RoFormer), beat-snap toggle,
     max/min clip length, merge gap inputs, start/cancel, linear progress + stage label,
     clips list with play (MediaPlayer/ExoPlayer for wav) and download (existing
     `ExportDownloader` pattern)

---

## 4. Notes

- Execution order: Phase 1 → 2 → 3, on a branch in this repo.
- After writing code, stop — no build/test runs unless the user asks (user's global rule).
- Kotlin imports: manage normally (user's .NET-only using rule does not apply).
- Heavy deps (~3 GB) are only needed for the audio-split feature itself; server startup
  and the copied tests do not require them.
- Job endpoints stay project-scoped (`/api/projects/{id}/audio-split/...`), 1:1 with the
  source commits — not the generic `/api/jobs/{id}` JobRunner style.
