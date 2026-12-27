# Controlled delayed playback decision qualification

Status: **all seven categories accepted on ExoEngine and MPV**; ten named instrumented methods passed on each engine. Production baseline: `1743f1da0b5297ebbb63a0ed7684d745414c33e9`. Original design revision 349; current evidence revision 361. Current production phone and TV runtime acceptance is separately bounded to their actual playback scenarios.

## Exact reviewed production contracts

- `PlayerViewModel.kt` in player/local: `autoPlayNext` is a session-scoped Deferred, initialized once; the natural-end callback and closing-outro path both await it. The natural-end path checks captured end-decision epoch and paused intent before and after dispatch. The outro path additionally checks item ID/index, active segment and active playback, with exact reservation retry on abandoned decision.
- `JellyfinServerSession.autoPlayNextEpisode()` calls `api.userApi.getCurrentUser()` and reads its configuration. This is not an episode-specific endpoint; other account/UI requests can use the same SDK call.
- `JellyfinPlayback.segments(itemId)` calls `api.mediaSegmentApi.getItemSegments(itemId.toUuid())`. Delayed segment responses are admitted only if transition generation and current UI item ID match before the request and after it.
- `NetworkTimeouts`: default request 30000 ms, connect 6000 ms, socket 10000 ms. A held response which exceeds the actual configured timeout is a timeout/fallback test, not proof that a valid delayed response was rejected.
- `CurrentAccount` already exposes a suspend `autoPlayNextEpisode(): Boolean?` port. Existing `FakeCurrentAccount` deliberately throws for this method; do not replace it globally or change release behavior just to implement the test.

## Proposed acceptance matrix

| Case | Required causal ordering | Acceptance oracle |
| --- | --- | --- |
| Natural end, no intervention | first episode ended; preference unresolved; complete true | same actual player advances once to second distinct episode |
| Natural end, same-item replay | first episode ended; preference unresolved; seek/replay same item; complete true | no obsolete transition or close; same item progresses after completion |
| Natural end, stale false | first episode ended; preference unresolved; seek/replay same item; complete false | no obsolete close/stop; same item progresses |
| Closing outro, pause | segment entered and skip reserved; preference unresolved; pause; complete true | no advance while paused; reservation can retry on active playback; one admitted transition only |
| Closing outro, item replacement | old skip reserved; replacement or same-ID reload; complete true | no old skip/stop applied to new context |
| Segment metadata A→B→A | first A request held; B applied; new A request applied; release first A last | new A segments and reservation remain unchanged; old response cannot republish |
| Release during wait | held decision/request; player release; release response | no late navigation, report, queue or segment update |

For the natural-end and outro cases require explicit event evidence of both suspension and intervening state change. A short video plus a generic sleep is insufficient. For segment metadata use distinct synthetic old/new payload markers and verify the visible seek-bar state or actual skip decision; equal lists cannot distinguish stale overwrite. At least one valid control must demonstrate the same delayed completion would normally be admitted without invalidation.

## Execution design

1. Prefer a test-only actual ViewModel/real engine integration using the existing account and media ports with explicit Deferred barriers, if the production construction path supports isolated bindings without modifying production defaults. Prove that the callback actually reached the awaited decision before allowing intervention. Inspect DI and lifecycle construction before implementing.
2. A live Jellyfin alternative must identify the exact SDK HTTP route and the specific player-originated request, not every account request. Arm only after authentication and catalog readiness, use only a disposable loopback server and synthetic accounts. Bound the hold strictly below the actual request/socket timeout, or explicitly verify a changed synthetic timeout through normal settings. Never interpret a timed-out request as a successfully delivered delayed response. Do not hold playback or unrelated server traffic.
3. Record monotonic ordered events and exact item/generation identity, request ID, response completion, actual seek/pause/replay, playing state, transition/close counts, and final progress. Reject missing or ambiguous causal ordering, wrong item, wrong response, cancellation mistaken for response delivery, unobserved progress, or stale process. No real tokens/credentials in evidence.
4. Use exact baseline/overlay source and fixture hashes, installed APK digest, actual named test results, bounded cleanup, and separate negative/positive controls. Preserve failed attempts. A test-only fake response qualifies the real product decision path with a controlled port, not real Jellyfin HTTP or physical display.

## Current boundary

Ordinary two-episode server ON/OFF playback was accepted on earlier `3bf90f7c` and current production `1743f1da`; current bounded phone [8/8](../evidence/current-phone-playback-integration-receipt.json) and TV [2/2](../evidence/current-tv-jellyfin-playback-receipt.json) results are separate from controlled delay. Actual ExoPlayer/MPV countdown tests on an earlier test-only overlay do not establish controlled delay acceptance. The accepted delayed decision tests use genuine production ViewModel, ExoEngine, MediaSession, queue and reporting logic with synthetic account/media/catalog/report ports, not actual delayed network responses. No production source or network timeout change is needed for these tests.

## Current evidence and remaining acceptance

| Category | Status | Named test / evidence |
| --- | --- | --- |
| Natural end, no intervention | Accepted | delayedTrueWithoutInterventionAdvances |
| Natural end, same-item replay | Accepted | delayedTrueAfterReplayDoesNotAdvance; delayedTrueAfterReplayThenPauseDoesNotAdvance |
| Natural end, stale false | Accepted | delayedFalseAfterReplayDoesNotClose; delayedFalseAfterReplayThenPauseDoesNotClose |
| Closing outro, pause | Accepted (ExoEngine) | pausedClosingOutroRetriesOnlyAfterResume |
| Closing outro, item replacement | Accepted (ExoEngine) | replacedStreamRejectsPendingOutroDecision |
| Segment metadata A→B→A | Accepted (ExoEngine) | lateFirstVisitSegmentsCannotOverwriteNewVisit |
| Release during wait | Accepted (ExoEngine, cancellation only) | releaseCancelsPendingEndDecision; releaseCancelsPendingSegmentLoad |

- [Three-case receipt](../evidence/delayed-end-viewmodel-receipt.json), overlay `329d07c3`, run [52022599350](https://github.com/decopa-eng/eRKVision/actions/runs/52022599350).
- [Six-case receipt](../evidence/delayed-end-paused-release-receipt.json), overlay `53cb1ca1`, run [52023570899](https://github.com/decopa-eng/eRKVision/actions/runs/52023570899). Rechecked original ZIP 17941174140, 13 unique entries, CRC valid, SHA256 1e1d6c9d1dbd9c61cc2562e8fa6416d06d5d1a8a5c57d668e4143ee126a3f960, six start/success pairs, final -1, empty Android crash log. Six distinct methods, not nine: the initial three were repeated.
- [Ten-case accepted receipt](../evidence/delayed-end-complete-receipt.json), overlay `c689cae7`, run [52024597532](https://github.com/decopa-eng/eRKVision/actions/runs/52024597532) SUCCESS: ten distinct named methods, 13-entry archive independently verified by the offline tool, zero Android crash entries. All seven categories accepted within the real ExoEngine/ViewModel synthetic-port scope. The ten-case overlay changes only an Android instrumentation test file relative to production.
- [MPV accepted receipt](../evidence/delayed-end-mpv-complete-receipt.json), exact overlay `1af098b0`, [52027203286](https://github.com/decopa-eng/eRKVision/actions/runs/52027203286) SUCCESS, 10/10. The failed first attempt remains recorded; surface readiness correction is test-only. All seven categories accepted on both engines using synthetic ports. Controlled real HTTP adapter qualification is separate, not yet accepted.
- The two release tests explicitly check cancelled waiters, offering responses after cancellation, and bounded absence of late effects. They do not claim delivery after destruction. The replacement test uses a distinct file URI of the same synthetic AVC bytes and a real quality-selection call; it does not prove a change in actual encoding/bitrate. No MPV controlled-delay or delayed HTTP acceptance claimed.
- Full category acceptance requires all applicable named methods passing on an exact overlay with original report and trace evidence. Do not count a partial release category as complete; do not sum overlapping runs or count code-only tests as accepted.

The acceptance matrix and original execution design above are retained. A passing test-only synthetic suite does not waive real-device, actual HTTP or release acceptance.
