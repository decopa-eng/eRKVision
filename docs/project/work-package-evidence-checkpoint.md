# Work-package evidence checkpoint — revision 666

Date: 2026-12-29. Canonical execution plan and feature scope remain controlling. This is a current traceability index, not a new acceptance database. Base main at review 2df0698388cc11b89dff35985200fa1b42046497; latest component-qualified cumulative candidate 8472c2f36281bfadadb29899135f0b6ddd54e97d. No transfer of older installed acceptance to that candidate.

## Verified scope accounting

Compared the 91 distinct feature rows in [current delivery evidence](current-delivery-evidence.md) with the primary ownership rows in [execution plan](execution-plan.md). Exactly 91 assignments, 91 distinct IDs, no omissions or duplicates. Historical evidence class counts below describe the preserved register, NOT current completion, and do not close any whole feature or work package. R is bounded runtime/build in the historic reference, H historical runtime, C component evidence, O open or insufficient specific evidence, OPT optional, DEF deferred. Current scoped evidence is linked separately.

| Package | Area | Primary IDs | R/H/C/O/OPT/DEF | Current software status | Evidence and open boundaries |
|---|---|---|---|---|---|
| WP-01 | Video and playback engine | 17 | 2/8/0/7/0/0 | PARTIAL_SOFTWARE | [Initial media admission](evidence/player-start-media-admission-receipt.json); earlier engine, cadence and recovery evidence retained. Installed startup on latest cumulative source, remaining codec/representation and actual output matrix. |
| WP-02 | Audio and AVR | 13 | 0/3/5/5/0/0 | PARTIAL_SOFTWARE | Audio policy, track, delay and native engine regression evidence in the canonical register. Remaining actual codec/route/AVR output acceptance; physical evidence last. |
| WP-03 | Resource performance | 4 | 1/0/1/2/0/0 | ACTIVE_SOFTWARE | [Version cancellation](evidence/download-cancel-version-preservation-receipt.json), [inventory barrier](evidence/orphan-sweep-read-barrier-receipt.json), [artwork HTTP](evidence/offline-artwork-http-integrity-receipt.json). [Cancellation owner admission](evidence/download-cancel-owner-admission-receipt.json) SOFTWARE_QUALIFIED (18/18). [Bulk deduplication](evidence/download-batch-deduplication-receipt.json) 5/5 and [restored-version removal](evidence/download-remove-restored-versions-receipt.json) 9/9 SOFTWARE_QUALIFIED. Installed transfer/cleanup acceptance, measured resource targets and concurrent storage/queue limits; physical storage and thermal measurements last. |
| WP-04 | Playback UX | 7 | 1/2/0/4/0/0 | ACTIVE_SOFTWARE | [Known-unreachable metadata](evidence/offline-item-known-unreachable-receipt.json); [partial player-open evidence](evidence/phone-downloaded-offline-player-open-receipt.json). [Actual offline session progression](evidence/phone-downloaded-offline-symbolic-session-receipt.json) +44,966 ms on ed4baa68 after restart and initial isolation. Confirmed parser mismatch; pause/resume and final isolation remain open on the latest cumulative source. |
| WP-05 | Premium UI | 5 | 4/1/0/0/0/0 | PARTIAL_SOFTWARE | Historical branded UI runtime, Turkish resource and accessibility evidence in register. Remaining exact-source phone/TV UX and final owner visual acceptance. |
| WP-06 | Authorized catalog and source handling | 17 | 2/4/5/5/1/0 | PARTIAL_SOFTWARE | Authorized local/Jellyfin and synthetic TMDB evidence; current-server metadata shortcut. Remaining authorized catalogue/metadata/runtime cases and live credentials/speech; A02 independent providers deferred. |
| WP-07 | Subtitles and recommendations | 11 | 2/6/2/0/1/0 | PARTIAL_SOFTWARE | Scoped native subtitle/import/PGS, alignment and translation component evidence in register. Remaining subtitle and profile recommendation scope, natural speech/physical acceptance. |
| WP-08 | Profiles and sync | 10 | 2/6/1/0/1/0 | PARTIAL_SOFTWARE | Five-profile runtime and household regression evidence in register. Remaining integration and real paired LAN/device sync, backup and conflict cases. |
| WP-09 | Security and update | 6 | 2/0/2/2/0/0 | PARTIAL_SOFTWARE | [Phone upgrade](evidence/credential-cumulative-phone-upgrade-receipt.json), [TV upgrade](evidence/credential-cumulative-tv-upgrade-receipt.json), [rollback journal policy](evidence/backup-journal-exclusion-receipt.json). Remaining exact cumulative security and package acceptance; owner-controlled durable signer, actual migration and release. |
| WP-10 | Whole-product admission | 0 | 0/0/0/0/0/0 | OPEN | No independent feature ID or final acceptance. Meaningful cumulative phone/TV build and regression, residual field matrix, owner release decision. |
| DEFERRED | Owner-deferred phone remote | 1 | 0/0/0/0/0/1 | DEFERRED | F-087 fully deferred by A02. No development or acceptance unless owner changes scope. |

Historical totals: R=16, H=30, C=16, O=25, OPT=3, DEF=1. No whole-package software closure inferred; WP-10 unnumbered, F-087 deferred.

## Owner-facing 39-group tracking

The existing aggregate is 19 software groups, 15 field/service groups and 5 final delivery groups, from the earlier owner-facing list. Only group 01 has an explicit software closure in the plan (revision 360 onward, [MPV delayed-end receipt](evidence/delayed-end-mpv-complete-receipt.json)); 38 groups remain without a recorded closure, not 38 bugs. The original full numbered list was not recoverable in the current review; do not invent names or promote groups from isolated passing cases. The primary WP/91-ID mapping above is exact and provides the auditable index for further reconciliation. Prioritize the verified canonical WP-03 download/storage and WP-04 playback UX assignments; no unsupported numerical mapping to the unrecovered 39-group list or new group closure. Do not use 1/39 as a development percentage. Field and owner gates stay separate and last; no paid work.

## Next action

Finish the current exact-source pause/resume and final-isolation gate using the corrected parser, then address the highest-impact incomplete software requirement. Avoid repeated identical component tests; integrate only at a meaningful boundary. Keep physical and release decisions pending.
