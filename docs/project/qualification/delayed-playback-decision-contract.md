# Controlled delayed playback decision qualification

Status: designed, **not executed**. Source baseline: `1743f1da0b5297ebbb63a0ed7684d745414c33e9`. Revision 349. Current integrated phone and TV runs must be reconciled separately before attributing any runtime acceptance to this baseline.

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

Ordinary two-episode server ON/OFF playback succeeded on earlier `3bf90f7c`; actual ExoPlayer/MPV countdown tests succeeded on an earlier test-only overlay; neither proves a pending server response survived an intervening action. The currently running phone and TV jobs do not claim this race coverage. No new production source change, timeout default change, duplicate APK build, or release claim is warranted merely to run a timing test.
