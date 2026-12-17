# v966 local UI latency checkpoint

## Evidence and limits

The supplied v966 log sample contains 28 approximate terminal-to-next-accepted-Start pairs within 180 seconds. Median was 23.712 s and p95 was 77.202 s. None were at or below 10 s. These pairs include external and user-interface waits and do not establish causality.

The 176 result capture probes had median 2067 ms and p95 4069 ms. The 55 nonzero targeted OCR observations had median 1332 ms. These are different populations and must not be added as a single end-to-end duration.

A local 1920x1080 synthetic image experiment compared the existing per-pixel sampler with bulk row reads. The measured averages were 12.965 ms and 14.008 ms respectively over 12 iterations after warmup. The slower experiment was discarded. This is a local microbenchmark, not a result-recognition end-to-end measurement.

## Changes

Beta startup already uses a fixed-delay scheduler. Remove the additional inner delay while the game process is absent while retaining two consecutive verified window observations, pause/work checks, recovery budgets and the scheduler delay. This removes one requested sleep of approximately 500 ms per absent-process poll. Actual elapsed savings depend on scheduling and external game readiness.

Matchmaking checkpoints now include monotonic elapsed milliseconds. Input sequencing and all existing authority and recovery checks remain unchanged. Result recognition behavior remains unchanged because no safe larger reduction was established.

## Verification

Run the startup policy, result telemetry and deck selection dispatch policy tests. Compare fresh comparable logs before making any claim about end-to-end improvement. No live runtime, deployment or online E2E verification was performed for this source-only checkpoint.

The focused test run passed 13 tests with zero failures or errors (7 startup, 2 result telemetry, 4 deck selection dispatch). The startup change has a modeled saving of one inner sleep per absent-process poll. No comparable live startup or deck-to-start after sample is available.

The earlier unconfirmed action remains unclassified. Matching authoritative Power.log and screenshot evidence was unavailable for a conclusive determination. No confirmation semantics were changed.

## Result capture phase instrumentation

The v969 supplied live sample contained 25 authorized result captures with a 2303 ms median, eight nonzero OCR observations with a 1496 ms median, and 189 foreground hold-to-release events with a 1065 ms median. These are different populations and cannot be added.

Result probe timing lines now include capture lock wait, foreground settle, screen capture, foreground release, and save durations within the same probe ID. An NA field means the phase was not entered. The screen capture field measures the native image acquisition call, while authorization checks and other work remain in the overall authorized capture duration. Phases can be absent on paths that do not acquire the foreground hold. The release field measures restoration of the previous topmost state. These measurements are synchronous and scoped to the probe thread.

No foreground wait was removed. A foreground window handle alone does not establish that composition has settled. No new live measurement or end-to-end improvement is claimed. Compare same-probe phase values in future logs before considering a wait change.

## Follow-up: synchronous recovery screenshot encoding

A further source-only change uses a faster lossless PNG compression setting for Beta recovery screenshots. It retains synchronous saving, existing file retention and all capture authority checks. Other channels and other screenshot events retain their original encoding. Larger files may reach the existing byte retention limit sooner.

The checked-in benchmark writes three 1920x1080 fixture images to local temporary files, with two warmups and five measured writes per setting. Median baseline → candidate times were 461 → 413 ms, 418 → 380 ms, and 414 → 342 ms. File sizes were 2,586,952 → 2,782,256, 2,514,367 → 2,673,731, and 2,390,618 → 2,572,317 bytes. This is a local encoding benchmark, not a measurement of the live capture stage.

The remaining full matchmaking sequence requests a 2–3 s wait and two 0.5–0.8 s waits, totaling 3–4.6 s if all stages run. They separate UI transitions and fresh observations, so removing them was not substantiated. Fresh Start proof captures and post-input observations remain required. The supplied 2.067 s capture and 1.332 s OCR medians do not isolate screenshot encoding or establish an end-to-end gain. External transition and queue waits remain unmeasured separately.

Focused tests passed 28 cases covering PNG pixel equality and write denial, capture authority, telemetry, retention and dispatch policy. No runtime or deployment actions were taken.
