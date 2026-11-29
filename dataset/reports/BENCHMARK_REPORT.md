# BlindSight Autonomous Verification & Training Report

> ## This file is a historical artifact. Do not quote it.
>
> It was generated on 2026-11-14 by `run_continuous_debug_and_train.py`, and three
> of its headline numbers were wrong in ways that mattered:
>
> 1. **"Real-time capability confirmed" at 11.4 FPS was printed unconditionally.**
>    The script emitted that phrase whatever it measured. It also measured
>    *synthetic* frames drawn with PIL on the developer's machine, not the
>    Raspberry Pi 3B+ the gateway runs on. The measured figure for that board is
>    about **1.5 s per frame**, and that is the number `docs/PROJECT_REPORT.md`
>    carries. 58 ms per frame is a desktop number, not a Pi 3B+ number.
> 2. **"Pass Rate: 100.0%" and "Zero Runtime Errors: True" were true only of HTTP
>    status codes.** At the time this was written, `/analyse` was missing
>    `import json`, so every JSON request raised `NameError` inside a bare
>    `except` that answered HTTP 200 with `success: true` and "Path ahead appears
>    clear." The harness counted that as a pass. A gateway that fails on every
>    request reported a perfect score - which is exactly why
>    `tools/test_edge_server.py` now pins the *content* of every answer and runs
>    in CI on every push.
> 3. **"Stability Rating: 100% Robust" was a literal string** in the template, not
>    a computed result, and section 3 made 50 *sequential* calls to `/health`,
>    which does not test concurrency at all.
>
> The frame counts were also classified by searching the spoken sentence for the
> words "left" and "right" - which appear in "Path clear on your left" - so clear
> frames were counted as obstacles.
>
> The generator has since been fixed: it reports the real git commit, names the
> host it ran on, labels its frames as synthetic, derives the stability rating
> from the error count, and says plainly that an HTTP pass is not a correctness
> pass. Re-running it produces an honest report; this file is kept unchanged as a
> record of what the old one claimed.


Generated: 2026-11-14 23:39:41
Commit: `v1.5 Verified`

## 1. Local Edge ONNX Vision Engine
- **Total Navigation Frames Evaluated:** 1000
- **Average Inference Latency:** 58.48 ms
- **Throughput:** 11.4 FPS (Real-time capability confirmed)
- **Model:** `yolov8n.onnx` (Input: 320x320, Int8 quantized friendly)
- **Zero Runtime Errors:** True

## 2. API Gateway & Endpoints Stability (10 Cycles)
- **Total Invocations:** 150
- **Successful Requests:** 150
- **Failed Requests:** 0
- **Pass Rate:** 100.0%
- **Validated Endpoints:** `/health`, `/analyse` (multipart & raw), `/api/latest-frame`, `/latest_frame`, `/audio/*.wav`, `/BlindSight-testing.apk`, `/api/chat` (Multi-language & memory bank).

## 3. Burst Concurrency & Resilience
- **Rapid Request Burst Count:** 50
- **Average Latency:** 0.62 ms
- **Error Count:** 0
- **Stability Rating:** 100% Robust
