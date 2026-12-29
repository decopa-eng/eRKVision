# Legacy 39-group workflow reconciliation — revision 674

Date: 2026-12-29. This is an explicitly provisional traceability document, **not the recovered verbatim original list or a new acceptance contract**. A retrieved summary of the earlier owner-facing eRKVISION conversation dated 2026-12-26 23:41:42 UTC identifies the ordered topics of groups 01–37; the original full table and exact closure criteria were not retrieved. Groups 38–39 remain unidentified (the recovered summary truncates at “final”). Repository execution plan independently corroborates group 01, group 02 and group 18 numbering. The WP/F-ID crosswalk below is a new editorial mapping, not original owner wording or scope authorization. Canonical 91-ID register and WP plan control. Links were checked against current main tree, not all reopened in this checkpoint; historical acceptance stays exact-source scoped.

19 software groups (01–19), 15 field/service groups (20–34), 5 final delivery groups (35–39). One explicit software closure (01) retained. All other groups lack verified original closure criteria and remain unclosed. 37/39 topic recovery is a retrieval statistic, not development completion. Physical/owner work remains last. No new feature or group closure inferred.

| Group | Recovered topic (paraphrase) | Proposed crosswalk | Current status | Evidence / remaining boundary |
|---|---|---|---|---|
| 01 | MPV delayed-response validation | WP-01 / F-057, F-062 | Explicit software closure recorded | [Delayed-end MPV](evidence/delayed-end-mpv-complete-receipt.json); revision 360. No physical promotion. |
| 02 | Real delayed HTTP | WP-01 / F-062; WP-06 / F-049 | Scoped evidence; closure not recorded | [Delayed Jellyfin HTTP](evidence/delayed-jellyfin-http-receipt.json); adapter-level evidence. |
| 03 | Engine switching | WP-01 / F-056–F-058 | Partial | Exact integrated engine switching matrix remains open. |
| 04 | RAM | WP-03 / F-059 | Partial | [Subtitle budget](evidence/device-subtitle-budget-admission-receipt.json), [artwork](evidence/tmdb-artwork-bounded-read-receipt.json); comparable measured PSS open. |
| 05 | CPU and startup | WP-03 / F-059, F-085; WP-01 / F-056 | Partial | [Resource retention](evidence/local-resource-retention-receipt.json); comparable current CPU/startup measurements open. |
| 06 | Network and buffering | WP-01 / F-060, F-063; WP-06 / F-047, F-049 | Partial | Historical controlled streams; current representation/buffer matrix open. |
| 07 | Cache and download | WP-03 / F-061, F-078 | Partial | [Restored removal](evidence/download-remove-restored-versions-receipt.json), [offline runtime](evidence/phone-downloaded-offline-runtime-success-receipt.json); broader quotas/concurrency open. |
| 08 | Playback UX | WP-04 / F-064–F-068, F-077, F-091 | Partial | [Offline runtime](evidence/phone-downloaded-offline-runtime-success-receipt.json); [PiP geometry](evidence/shared-pip-display-geometry-receipt.json) 6/6 scoped-qualified. |
| 09 | Subtitle compatibility | WP-07 / F-069–F-073, F-075, F-076 | Partial | [Device import](evidence/device-subtitle-import-staging-receipt.json); full current format matrix open. |
| 10 | Automatic subtitle sync | WP-07 / F-074 | Partial | Historical alignment evidence; current broader scope in F-074. |
| 11 | 32-bit subtitle translation | WP-07 / F-090 | Partial | [Translation component](evidence/translation-component-independent-receipt.json); ABI-specific acceptance not inferred. |
| 12 | Profiles | WP-08 / F-035–F-039, F-041, F-042, F-044, F-079 | Partial | [Five profiles](evidence/five-profile-phone-qualification-receipt.json); remaining integration/backup. |
| 13 | Recommendations | WP-07 / F-040, F-089 | Partial | Component evidence; AI relevance distinct from deterministic ranking. |
| 14 | Premium UI | WP-05 / F-023–F-026, F-034 | Partial | [Phone profile launch](evidence/profile-launch-phone-runtime-receipt.json), [TV profile launch](evidence/profile-launch-tv-runtime-receipt.json); current UX and owner acceptance open. |
| 15 | Sources and filters | WP-06 / F-027–F-032, F-045–F-055, F-088 | Partial | Authorized-source scope only; remaining filter and reliability cases. |
| 16 | Native security | WP-09 / F-080, F-082–F-084 | Partial | Native-only and permission audits in register; no whole-group closure. |
| 17 | Application security | WP-09 / F-080–F-084 | Partial | [Credential migration](evidence/credential-android-migration-receipt.json); full current security acceptance open. |
| 18 | APK size | WP-03 / F-059, F-085; WP-10 | Scoped package measurement qualified; original closure unverified | [Phone baseline](evidence/phone-apk-size-baseline-receipt.json), [TV baseline](evidence/tv-apk-size-baseline-receipt.json); [current package measurements](evidence/cumulative-resource-package-checkpoint-receipt.json) PASS (eight APKs). |
| 19 | Licenses | WP-09 / WP-10 cross-cutting | Partial | [FFmpeg license scope](evidence/truehd-ffmpeg617-license-scope-receipt.json); final complete package compliance remains open. |
| 20 | 4K UHD | WP-01 / F-001, F-002, F-060 | Field last | Historical software evidence; physical output not accepted. |
| 21 | HDR and 10-bit | WP-01 / F-003, F-005, F-009 | Field last | Actual display/codec matrix remains open. |
| 22 | Hardware decoding | WP-01 / F-004, F-006 | Field last | Actual decoder and device qualification open. |
| 23 | Display mode | WP-01 / F-007, F-008 | Field last | Actual output mode/restoration open. |
| 24 | AVR passthrough | WP-02 / F-012–F-017, F-022 | Field last | Actual AVR input confirmation open. |
| 25 | A/V sync | WP-02 / F-019 | Field last | Measured timing on actual output open. |
| 26 | Audio and channel management | WP-02 / F-018, F-020, F-021, F-050, F-051 | Field last | Route and output qualification open. |
| 27 | Android TV local files | WP-06 / F-055; WP-04 / F-077 | Field last | Authorized local path and device UI acceptance. |
| 28 | SAF | WP-06 / F-055; WP-07 / F-071 | Field last | Actual document provider grants/restore; no broad permissions. |
| 29 | Phone–TV sync | WP-08 / F-043 | Field last | Actual paired LAN devices and reconciliation. |
| 30 | Live TMDB | WP-06 / F-029, F-030, F-032 | Service last | Owner-authorized token and live API acceptance. |
| 31 | Authorized Jellyfin | WP-06 / F-088 | Service last | Synthetic acceptance exists; owner server acceptance separate. |
| 32 | Turkish voice search | WP-06 / F-033 | Field/service last | Actual Turkish speech and permission acceptance. |
| 33 | Automatic Turkish subtitle translation | WP-07 / F-090 | Field/service last | [Phone translation runtime](evidence/cumulative-translation-phone-runtime-receipt.json); natural speech/quality acceptance open. |
| 34 | Cast | WP-01/WP-04 cross-cutting; no distinct primary F-ID established | Field last | Original group topic recovered; no new scope inferred. |
| 35 | Persistent signing | WP-09 / F-086; WP-10 | Final delivery open | Owner-controlled durable signing; no private key in public CI. |
| 36 | Secure update | WP-09 / F-086 | Final delivery open | [Phone upgrade](evidence/credential-cumulative-phone-upgrade-receipt.json), [TV upgrade](evidence/credential-cumulative-tv-upgrade-receipt.json); real release migration open. |
| 37 | Integrated regression | WP-10 | Final delivery open | Latest meaningful cumulative package gate passed on dd30095c; final exact-source acceptance open. |
| 38 | Not recovered (final delivery group) | Unmapped | Unknown original title/criteria; open | Do not infer from generic final tasks. |
| 39 | Not recovered (final delivery group) | Unmapped | Unknown original title/criteria; open | Do not infer from generic final tasks. |

Next: recover the original complete list and criteria if available; reconcile each against the exact evidence register before any additional group closure. Continue material software work first, without requiring field/service access for software scope.
