# eRKVISION

**BEYOND THE SCREEN**

Formerly eRKFliX. Canonical repository: [decopa-eng/eRKVision](https://github.com/decopa-eng/eRKVision).

Personal-use native video player for Android phones and Android TV.

## Current verification — revision 399 (2026-12-27)

**Earlier broader integrated phone runtime:** source `9ca3f6d7f3988e4bab5020565218313200e89099`, [CI](https://github.com/decopa-eng/eRKVision/actions/runs/52010907530), [independently reconciled evidence](docs/project/evidence/outro-integrated-resource-phone-receipt.json). Eight debug package reports, 132 native records, audited installed-file SHA-256 and 17 synthetic API35 x86_64 phone markers passed (ZIP, closed TMDB, translation, audio selection, profile playback). No APK binary published; archive is not an installer. Five-session resource comparison against b5030ae2 used matching fixture bytes: late-close PSS first-to-fifth growth 2438 to 2867 KiB, fifth-close RSS 298152 to 287672 KiB. Mixed descriptive result, not a causal optimization or leak-free finding (separate emulators and source/preconditioning differ).

**Earlier segment/Cast software qualification:** source `c989dd2216f7bcad5baf8f29942a1fc3d074929d`, [952 passing executions and both Libre app compiles](https://github.com/decopa-eng/eRKVision/actions/runs/52016633507) (623 Player, 75 Architecture, 62 Cast Libre, 192 Cast Proprietary; 62 Cast identities overlap), [receipt](docs/project/evidence/segment-cast-compatibility-regression-receipt.json). Unchanged Domain has [461 predecessor cases](docs/project/evidence/segment-skip-admission-partial-receipt.json), for 1,351 distinct identities across evidence, not a single run. Prior Cast caller failures resolved. [Actual two-engine natural-end/replay](https://github.com/decopa-eng/eRKVision/actions/runs/52013066969) and [paused countdown](https://github.com/decopa-eng/eRKVision/actions/runs/52014671272) passed on earlier overlays.

**New bounded actual Jellyfin episode runtime:** [52017026708](https://github.com/decopa-eng/eRKVision/actions/runs/52017026708) on `3bf90f7cb607bdd493d5619b4e4e629fe4dd3198` passed autoplay ON (actual next episode playing) and OFF (no next episode for 20 seconds), [receipt](docs/project/evidence/jellyfin-episode-autoplay-retry-receipt.json). First harness failure is retained separately. **Latest notice-only successor:** `1743f1da0b5297ebbb63a0ed7684d745414c33e9`, [both generated app LGPL metadata checks](https://github.com/decopa-eng/eRKVision/actions/runs/52018269827) passed, exact eight Jellyfin SDK 1.9.4 dependency references per app, [receipt](docs/project/evidence/offline-lgpl-notice-receipt.json). [Current-source phone integration](https://github.com/decopa-eng/eRKVision/actions/runs/52018987604) SUCCESS on 1743f1da: two actual Jellyfin episode cases and six local profile playback markers, same installed APK digest and packaged LGPL metadata verified; [receipt](docs/project/evidence/current-phone-playback-integration-receipt.json). This is an earlier bounded phone playback result, not a repeat of the older broader ZIP/translation/audio/resource matrix. [Current-source TV playback](https://github.com/decopa-eng/eRKVision/actions/runs/52019834194) SUCCESS on 1743f1da: actual D-pad selection, both 1280x720 and 640x360 DirectPlay sessions and independent decoder geometry/first frame, installed digest and packaged LGPL notice verified; [receipt](docs/project/evidence/current-tv-jellyfin-playback-receipt.json). No actual Cast receiver, live delayed HTTP, TV local acquisition, physical AVR/HDR, live TMDB, durable signing or release acceptance.

**Controlled delayed playback qualification:** [ten named tests](https://github.com/decopa-eng/eRKVision/actions/runs/52024597532) SUCCESS on test-only `c689cae7`, baseline `1743f1da`, all seven planned categories accepted on real ViewModel/ExoEngine with synthetic ports, [verified receipt](docs/project/evidence/delayed-end-complete-receipt.json). Older three/six test runs overlap; do not sum them. Includes paused replay, closing outro retry, same-item source replacement, A-B-A metadata and cancellation on release. No actual delayed HTTP, changed encoding/bitrate or physical output acceptance. [MPV-specific qualification](https://github.com/decopa-eng/eRKVision/actions/runs/52027203286) SUCCESS on test-only `1af098b0`: 10/10, all seven categories, exact engine and surface/first-frame callback markers; [receipt](docs/project/evidence/delayed-end-mpv-complete-receipt.json). Both engines accepted in the controlled synthetic-port scope, no live delayed HTTP or physical acceptance.

**Focused software evidence, revision 381:** [708 player/architecture cases](https://github.com/decopa-eng/eRKVision/actions/runs/52031908167) on 5a8f708a; [671 domain/download/architecture cases](https://github.com/decopa-eng/eRKVision/actions/runs/52033081221) on 924dcc13; [62 Home cases](https://github.com/decopa-eng/eRKVision/actions/runs/52034153561) on 654f1a9a; [97 ratings/architecture cases](https://github.com/decopa-eng/eRKVision/actions/runs/52036205775) on gzip test overlay 90cfd04b; [93 subtitle/architecture cases](https://github.com/decopa-eng/eRKVision/actions/runs/52038589002) on 7620baac; [212 download/architecture cases](https://github.com/decopa-eng/eRKVision/actions/runs/52039921822) on 365062d7. [Reconciled union receipt](docs/project/evidence/regression-identity-union-receipt.json): 1,587 distinct raw XML test identities across seven selected archives including earlier Cast, no failures/errors/skips; not a single current-source test run or feature-completion percentage. All seven original archives independently re-read, SHA256 and CRC checked. [Phone package measurements](docs/project/evidence/phone-apk-size-baseline-receipt.json) and [TV package measurements](docs/project/evidence/tv-apk-size-baseline-receipt.json) on 327ab590: 16 debug/unsigned optimized APK reports, all packaged LGPL notices verified; ARM64 optimized phone 70,408,152 bytes, TV 67,491,816 bytes. No latest-source or signed-release measurement inferred. **Earlier bounded integrated runtime acceptance:** 365062d721ccdc7f75df9c9f48d720ac64158376, [phone 8/8](https://github.com/decopa-eng/eRKVision/actions/runs/52040460338) and [TV 2/2](https://github.com/decopa-eng/eRKVision/actions/runs/52040468359), [phone receipt](docs/project/evidence/current-phone-cumulative-runtime-receipt.json), [TV receipt](docs/project/evidence/current-tv-cumulative-runtime-receipt.json). Both original report ZIPs independently verified; built/installed x86_64 APK digests agree in reports, exact LGPL records passed. Phone synthetic Jellyfin autoplay on/off and local profile playback; TV actual D-pad two-source 720p/360p DirectPlay and first-frame/decoder evidence. No APK bytes distributed, physical or full release acceptance. Earlier 1743f1da evidence remains historical. **Current single-source software regression:** [52042757945](https://github.com/decopa-eng/eRKVision/actions/runs/52042757945) SUCCESS on 365062d7, 13 suites/12 modules, 3,156 passed executions and 3,094 distinct successful identities, zero failures/errors/unexpected skips, 11 capability-inapplicable and two live-fixture-only exclusions. [Verified receipt](docs/project/evidence/current-cumulative-regression-receipt.json). Earlier 1,587-identity union remains historical, not additive. [Both current live contracts](https://github.com/decopa-eng/eRKVision/actions/runs/52043661370) SUCCESS, [receipt](docs/project/evidence/current-jellyfin-live-contracts-receipt.json). Combined same-source offline/live union: 3,096 distinct successful identities across two runs; 11 capability-inapplicable tests remain excluded. Not Android audio output or full release acceptance. **Complementary current UI/data qualification:** [initial five-suite result](https://github.com/decopa-eng/eRKVision/actions/runs/52045887007) four unaffected suites passed and two obsolete TV assertions failed; [corrected full TV retry](https://github.com/decopa-eng/eRKVision/actions/runs/52047146701) SUCCESS on test-only df03f8a6, production unchanged. [Receipt](docs/project/evidence/current-tv-regression-retry-receipt.json): 1,014 passed across five complementary modules, 4,110 combined module-qualified successful identities with prior offline/live evidence, not a single execution. Full profile theme personalization F-034 remains open. **Bounded optimized phone release update:** [52047094468](https://github.com/decopa-eng/eRKVision/actions/runs/52047094468) SUCCESS on 365062d7; [receipt](docs/project/evidence/current-phone-release-upgrade-receipt.json). Actual API35 x86_64 same-disposable-signer adb install -r from 2.11.1 to version-only 2.11.2 overlay, reported installed APK hashes match, selected profile/favorite/00:18 saved position retained, direct reopen first frame and second-profile isolation passed. Empty crash buffer. No changed-schema migration, physical-device, durable signing or distribution approval. **Backup structural hardening:** [ce855ec0](https://github.com/decopa-eng/eRKVision/commit/ce855ec06be22fa072c8482789eeb73e557a07d2) [regression](https://github.com/decopa-eng/eRKVision/actions/runs/52047908479) SUCCESS, 465 domain + 511 application + 75 architecture = 1,051 successful cases, four new backup cases, zero failures/errors/skips. [Receipt](docs/project/evidence/portable-backup-json-regression-receipt.json). New source focused acceptance; previous 4,110 identities belong to prior production source, not an all-suite rerun on ce855ec0. **Pairing and sync ownership hardening:** [socket regression](https://github.com/decopa-eng/eRKVision/actions/runs/52050473452) 589 passed on 020c5a3a, [derived key regression](https://github.com/decopa-eng/eRKVision/actions/runs/52051000822) 591 passed on e69509a7, [normal vault wire-key regression](https://github.com/decopa-eng/eRKVision/actions/runs/52051696506) 593 passed on 6ec38711, [latest focused receipt](docs/project/evidence/vault-wire-ownership-receipt.json). These overlapping suites replace earlier results in their scope; not additive and not full current-source integration. [Activation candidate ownership correction](https://github.com/decopa-eng/eRKVision/commit/fd7b6a5b9d902699ac7fe1ab8feb9e606bd95203), [regression](https://github.com/decopa-eng/eRKVision/actions/runs/52053054357) SUCCESS (595 cases, zero failures/errors/skips), [receipt](docs/project/evidence/activation-candidate-ownership-receipt.json). **Latest bounded phone runtime:** [52053835564](https://github.com/decopa-eng/eRKVision/actions/runs/52053835564) SUCCESS on fd7b6a5b, 8/8 synthetic playback/profile scenarios, 13 prerequisite verdicts, installed APK digest match and empty crash buffer. [Receipt](docs/project/evidence/current-phone-ownership-runtime-receipt.json). Not a new complete unit-suite rerun, actual backup/pairing UI or release acceptance. [Second optimized TV attempt](https://github.com/decopa-eng/eRKVision/actions/runs/52051976386) reached both profile creation observations but timed out before completing baseline verification or installing successor. [Receipt](docs/project/evidence/current-tv-release-upgrade-second-attempt-receipt.json). [Third TV attempt](https://github.com/decopa-eng/eRKVision/actions/runs/52054694588) remains pending; no update retention or successor playback acceptance. No durable signing or distribution. Software-first/field-last directive in execution plan revision 360 controls.

**Historical resource baseline:** source `b5030ae229b43e1a651d360fb4778ad310463543`, [CI](https://github.com/decopa-eng/eRKVision/actions/runs/51982198607), [independently reconciled evidence](docs/project/evidence/player-release-resource-phone-runtime-receipt.json). Eight debug packages and 132 native records passed static checks; installed APK SHA-256 matched audited build in CI. API35 x86_64 phone emulator passed eleven synthetic scenarios and the initial resource measurement. Median playing PSS 151402 KiB, RSS 301226 KiB, process CPU 9.37% of one core, UI open/picker-to-first-frame label 16946 ms. This is a single synthetic debug baseline, not physical performance, measured improvement or a leak diagnosis. **No APK binary download was published.** Evidence archive is not an installer.

[Five-session retention](https://github.com/decopa-eng/eRKVision/actions/runs/51987304104) on b5030ae2: 16 samples, 32 raw records, late-close PSS +2438 KiB first-to-fifth. [Earlier comparison](https://github.com/decopa-eng/eRKVision/actions/runs/51991591901) cancelled during assembly; the later completed mixed resource comparison is documented above. [1,670 combined](https://github.com/decopa-eng/eRKVision/actions/runs/51974172787), [696 transport](https://github.com/decopa-eng/eRKVision/actions/runs/51990642434), [615 storage](https://github.com/decopa-eng/eRKVision/actions/runs/51994930975), [five Android storage](https://github.com/decopa-eng/eRKVision/actions/runs/51997511684), [208 download](https://github.com/decopa-eng/eRKVision/actions/runs/52003381743) and [1,148 delayed autoplay](https://github.com/decopa-eng/eRKVision/actions/runs/52006107096) retain exact source scopes; counts overlap. See [execution plan](docs/project/execution-plan.md).

No current local TV acquisition, physical AVR/HDR, native security admission, live TMDB, durable update signing or distribution acceptance. Debug certificates vary between builds; **do not uninstall or clear existing app data** to bypass signature incompatibility. Historical links below are retained solely for traceability and may expire; they do not represent current downloads or current-source acceptance.

## Historical delivery checkpoint — revision 143 (2026-12-25)

**Previously independently package/runtime-qualified debug candidate:** source `53c9dfe61e7aa77536c3ddf0a36580db03c1a24c`, [eight APKs](https://github.com/decopa-eng/eRKVision/actions/runs/51826929537/artifacts/17864179570), expires 2026-12-28 21:26:48 Turkey time. [Integrated build](https://github.com/decopa-eng/eRKVision/actions/runs/51826929537), [signature/native audit](https://github.com/decopa-eng/eRKVision/actions/runs/51829158866), [actual 16 KiB phone](https://github.com/decopa-eng/eRKVision/actions/runs/51829158825) and [actual TV capability guard](https://github.com/decopa-eng/eRKVision/actions/runs/51829158839) passed. Integrated real Android local 720p/1080p/720p decoder switching passed. The TV capability guard is not actual local TV playback: no usable system document picker. Fifth distinct debug certificate is incompatible with all four earlier previews. Do not uninstall or clear existing data. New local TV display-session source `d3c7a998` passed [software qualification](https://github.com/decopa-eng/eRKVision/actions/runs/51829318397) but is not packaged. Physical modes, HDR/Main10, smooth UHD, live TMDB, durable signing and release acceptance remain open. Prior UHD measurements below are from the preceding video preview, not this package.

### Previous qualified video preview (retained; revision 132)

**Previously independently package/runtime-qualified debug candidate:** source `9227e097c3a9cbeef35051b1d95a60c2e4940844`, [eight APKs](https://github.com/decopa-eng/eRKVision/actions/runs/51814425847/artifacts/17860631023), expires 2026-12-28 19:41:58 Turkey time. [Build](https://github.com/decopa-eng/eRKVision/actions/runs/51814425847), [signature/native audit](https://github.com/decopa-eng/eRKVision/actions/runs/51816346967), [actual 16 KiB phone](https://github.com/decopa-eng/eRKVision/actions/runs/51816347798) and [actual TV capability guard](https://github.com/decopa-eng/eRKVision/actions/runs/51816346979) passed. [Actual bounded UHD telemetry](https://github.com/decopa-eng/eRKVision/actions/runs/51816346983) measured 7.55% AVC and 75.44% HEVC renderer dropped-buffer fractions on API35 x86_64 emulator, zero observed post-frame buffering for both; **smooth UHD performance is not accepted**. Not physical display loss or comparative hardware evidence. Fourth distinct debug certificate: incompatible with all three earlier previews for in-place update. Do not uninstall or clear data. No usable TV document picker, physical HDR/Main10, live TMDB, durable signing or final release acceptance. New geometry and source diagnostics source changes are outside this APK. See [execution plan](docs/project/execution-plan.md).

### Previous qualified storage preview (retained)

**Previous independently qualified debug candidate:** source `4a0098b54f1ab171533813489abbf57f4eb6e66b`, [eight APKs](https://github.com/decopa-eng/eRKVision/actions/runs/51798870933/artifacts/17854456998), expires 2026-12-28 17:40:32 Turkey time. [Build](https://github.com/decopa-eng/eRKVision/actions/runs/51798870933), [signature/native audit](https://github.com/decopa-eng/eRKVision/actions/runs/51801326070), [actual 16 KiB phone](https://github.com/decopa-eng/eRKVision/actions/runs/51801326105) and [actual TV capability](https://github.com/decopa-eng/eRKVision/actions/runs/51801325988) passed. All five combined actual Android storage/vault cases passed. **Third distinct debug certificate: incompatible with both earlier previews for normal in-place updates.** Do not uninstall or clear data. [Update continuity](docs/project/debug-update-continuity.md). [Read-only physical preflight](docs/project/physical-preview-preflight.md) now supports all three original archives; 11 synthetic helper tests, 24 actual APK hashes and six wrong-selection rejections passed. No physical device contacted, no compatible TV ZIP playback, live TMDB, physical or release acceptance.

### Previous qualified voice and suggestions preview (retained)

**Previous independently qualified debug candidate:** source `49d3c38e30b25dd83a9a74590f0f065f6a48bdb9`, [eight APKs](https://github.com/decopa-eng/eRKVision/actions/runs/51787810999/artifacts/17849719604), expires 2026-12-28 16:03:54 Turkey time. [Build](https://github.com/decopa-eng/eRKVision/actions/runs/51787810999), [signature/native audit](https://github.com/decopa-eng/eRKVision/actions/runs/51789756027), [actual 16 KiB phone](https://github.com/decopa-eng/eRKVision/actions/runs/51789756004) and [actual TV capability](https://github.com/decopa-eng/eRKVision/actions/runs/51789756082) passed. Includes voice search, deterministic suggestions, Jellyfin enrichment and Home account isolation changes. **Different debug signing certificate: not an in-place update of the previous preview.** Do not uninstall or clear data; [update continuity and backup limitations](docs/project/debug-update-continuity.md). No compatible TV ZIP playback, actual microphone quality, live TMDB, physical or release acceptance.

### Prior runtime-accepted baseline (retained)

Exact integrated debug preview: `dcc5af3d2b069e1cd3938d39f0c17163d676b927`. [Download eight phone/TV APKs](https://github.com/decopa-eng/eRKVision/actions/runs/51778275738/artifacts/17845479710) (expires 2026-12-28 14:46:55 Turkey time). [Build](https://github.com/decopa-eng/eRKVision/actions/runs/51778275738), [independent signature/native audit](https://github.com/decopa-eng/eRKVision/actions/runs/51780625875) and [actual 16 KiB phone runtime](https://github.com/decopa-eng/eRKVision/actions/runs/51780215039) passed. [Actual TV](https://github.com/decopa-eng/eRKVision/actions/runs/51780215020) passed D-pad capability-error and closed TMDB inspection, not TV ZIP playback; [three official image probes](docs/project/zip-current-acceptance.md) establish the tested DocumentsStub restriction. No final release or physical acceptance.

- [Current 91-ID evidence register](docs/project/current-delivery-evidence.md): exact versus historical/component evidence, remaining requirements, no completion percentage.
- [Exact physical preflight](docs/project/physical-preview-preflight.md): original artifact hash and installed APK identity; 11 helper tests and three original archive checks passed, no device contacted.
- [TMDB A03](docs/project/direct-tmdb-metadata.md): direct local film/series metadata, 63 component cases and real shared UI checks, production activation remains closed until approved attribution/live consent.
- [Canonical feature scope v1.2](docs/project/feature-scope-v1.2.md): A02 defers F-087 (phone as TV remote) and independent online catalog/provider work; Plex/Emby deferred, Jellyfin/local libraries, automatic phone/TV sync and original AVR passthrough remain active. A03 adds TMDB metadata only, not independent streaming sources.

The remaining sections below preserve historical decisions and research as of their recorded dates. They do not override this checkpoint, the canonical scope or later evidence.

## VID-POL-001 — Owner-approved scope (2026-12-23)

- Private household use only, with multiple independent local profiles supporting at least four household members (owner amendment, 2026-12-23).
- No commercial distribution, subscriptions, Google Play publication, public multi-tenant service or enterprise infrastructure. Household profiles are explicitly in scope.
- Native playback is mandatory: no WebView, iframe playback or hidden browser.
- Target real 2160p (4K), multiple audio tracks and external subtitles.
- Prefer on-device operation without an additional backend; minimize unnecessary dependencies and complexity. Authenticated household phone/TV synchronization and remote control are explicitly in scope under VID-SCOPE-001.
- Source access must respect technical access controls; personal use does not establish content rights.
- Do not report a provider as working until playback evidence exists.

## VID-SCOPE-001 — Historical functional scope v1.1 (superseded by A02)

[Historical 91-feature register and acceptance intent](docs/project/feature-scope-v1.1.md). The owner accepted 86 baseline features and eight selected additions (three overlaps, five new requirements). Includes household automatic synchronization, phone remote, Turkish voice search, Jellyfin (Plex and Emby deferred), AI recommendations, Turkish subtitle translation, automatic subtitle synchronization and PiP. Feature definition approved; source-first implementation restriction remains. Original candidate admission 0/67.

## Brand and upstream strategy — 2026-12-23

[VID-ADR-001: approved development strategy](docs/project/adr-001-upstream-strategy.md): Ephyra primary base, CinemaOS premium playback reference, official Jellyfin client compatibility reference, original eRKVISION UI, targeted new modules. No upstream import yet. [Approved logo inventory and integrity manifest](assets/branding/README.md): two original PNG masters committed and verified. Historical research uses the former project name and remains intact.

## Historical research baseline — 2026-12-23

Status at that historical checkpoint (superseded by current delivery above): **research only; no Android application, APK or provider adapter had yet been implemented or tested in this repository.**

The following records consolidate the preceding conversation's public-documentation research. They are not independent live network or device tests performed for this commit. Revalidate documentation, availability and dependency versions before implementation.

### Candidate inventory

Original FMHY list: 40 entries (39 named sites and one P-Stream group); 38 entries advertised 4K, of which 37 are named sites. Flixer and Hexa were listed as 1080p and are out of the initial 4K investigation scope. Quality labels are third-party claims, not measured playback results. Numbered mirrors are not counted separately.

| Candidate | Recorded finding | Native 4K evidence |
| --- | --- | --- |
| Nexa | Publisher advertises native Android/TV apps and 4K. Engine and third-party media contract not independently verified. | None |
| P-Stream group | Earlier research identified a provider/player separation and native-player target in related public documentation. Main web project reportedly archived; exact revision and claims need revalidation. Basement and Aether are related candidates, not additional counted entries. | None |
| RiveStream | Public embed documentation; direct native media interface not established. | None |
| 7Movies | Reported link to VidRift embed service. | None |
| Movy, Racz | Reported links to Vidy embed service. | None |
| BingeBang | BingeAPI advertises HLS/MP4 and 4K; documented integration is embed-oriented. | None |
| Chillflix | Reported embed player API. | None |
| Vumeto | Metadata API reported; not evidence of a media API. | None |
| Catflix | Prior research reported third-party integration restrictions; no verified direct interface. | None |
| PopcornMovies, BingeBox, Atlantic, fprime, ShuttleTV, SweetFox, 111flix, FlyStream, CineLite, Vivarium, Sinya, ArrowTV, Cinezo, Cinejoy | Prior browsing was limited or inconclusive; no verified native media interface. | None |
| Way2Movies, MoanaTV, Cuebox, Reelix, CorsFlix, Sleepy, MeowTV, FlickyStream, Ghostflix, WolfTV, Dulo, Spacedom, Toflix, Vuflix | Prior browsing was limited or inconclusive; no verified native media interface. | None |

A website that plays video in a browser, an iframe API, a native first-party app, and a documented direct media interface are distinct evidence categories. Lack of a verified API does not prove technical impossibility. Do not bypass DRM, authentication or other access controls. No extraction endpoints, credentials or provider bypass code are included.

### Public references to revalidate

- Candidate inventory: https://fmhy.net/video
- Nexa application claims: https://nexa.mov/apps
- P-Stream project: https://github.com/p-stream/p-stream
- RiveStream embed documentation: https://www.rivestream.app/embed/docs
- Media3 release notes: https://developer.android.com/jetpack/androidx/releases/media3
- Media3 supported formats: https://developer.android.com/media/media3/exoplayer/supported-formats
- Media3 demo: https://developer.android.com/media/media3/exoplayer/demo-application
- Media3 analytics: https://developer.android.com/media/media3/exoplayer/analytics
- Compose for TV: https://developer.android.com/training/tv/playback/compose
- Reference test assets: https://testassets.dashif.org/
- Reference 4K demonstration: https://bitmovin.com/demos/4k

## Proposed minimal architecture

Kotlin + AndroidX Media3/ExoPlayer, shared playback and source contracts, Compose phone UI and TV D-pad/focus UI. Start with a single player engine. Use minimal local persistent storage for independent household profiles, favorites, playback position and per-profile preferences. Use documented or user-supplied media URLs for native playback. Prefer HTTPS, standard HLS/DASH and progressive MP4/MKV; codec and HDR support depend on device capabilities and the actual stream. A separate libVLC/libmpv fallback is not justified without measured failures.

Media3 1.11.2 was reported in the previous research as the stable version on 2026-12-21; verify against official release notes before pinning it. No dependency versions are pinned by this document.

Native source contract should represent URI, media type, optional authorized request configuration, available subtitles/audio, and evidence provenance. Keep catalog metadata separate from playback. Never log secrets or signed query strings.

## Evidence and acceptance

| Gate | Acceptance criterion | Status |
| --- | --- | --- |
| G1 | Documented or user-authorized direct test media, no web player dependency | Pending |
| G2 | Native Media3 playback renders a first frame | Pending |
| G3 | Selected and rendered video resolution confirms 2160p; record codec and decoder | Pending |
| G4 | 120 seconds uninterrupted playback; record startup time, buffering, dropped/rendered frames | Pending |
| G5 | Seek, audio selection and subtitle selection work when tracks exist | Pending |
| G6 | Actual Android phone and Android TV runs, including remote navigation | Pending |

Provisional performance targets: first frame within 10 seconds and dropped frame ratio below 1% under a specified test network; these are targets, not measurements. Distinguish manifest-advertised resolution, selected format, rendered video size and display mode. Use Media3 AnalyticsListener and playback metrics. Test authorized reference assets first to isolate player failures from provider failures.

Evidence record: test date, source provenance, device/model/OS, player version, stream type, selected/rendered dimensions, codec, decoder, elapsed playback, first-frame latency, rebuffer count/duration, dropped/rendered frames, seek/audio/subtitle result, and sanitized logs.

## Historical status and next steps (superseded)

- Advertised 4K candidates: 38 entries (including one group).
- Independently demonstrated native 4K candidate providers: **0**.
- Physical Android phone and TV playback tests: **0**.
- Prior conversation reported FFmpeg/FFprobe and Java available but no Android SDK, ADB, Gradle or emulator in its execution environment. This commit does not repeat that environment inspection.
- First establish native reference playback, then validate documented direct media interfaces individually. Do not begin elaborate catalog/UI work before this feasibility gate.
- No hosted CI, release, APK, or provider implementation is introduced by this documentation commit.

## Premium audio requirement (2026-12-23)

The owner requires high-quality audio alongside 4K native video: prioritize DD+ Atmos, TrueHD Atmos, DTS:X, DTS-HD MA, lossless/multichannel audio and compatible HDMI passthrough. Actual codec, object metadata, routed output and receiver confirmation are separate evidence gates. Owner amendment VID-SCOPE-001-A01 makes original encoded-audio passthrough to a compatible AVR mandatory, with receiver-reported format verification. Preserve original tracks where supported; use clearly labeled compatible fallbacks that do not count as original-bitstream acceptance. No provider or Android immersive playback is verified yet.

See [premium audio research and reproducible 11-configuration local codec test](docs/research/2026-12-23-premium-audio.md). The tests demonstrate software decoding only, not Atmos rendering or Android playback.

## Research-first decision (2026-12-23)

Owner requires necessary source research and concrete evidence before application coding. All material findings and blockers must be recorded in this repository. See the [38-entry source evidence matrix](docs/research/2026-12-23-source-evidence-matrix.md) for the current per-candidate status. Research gate remains OPEN; 0/38 candidate native 2160p integrations proven. Do not implement the application while this decision remains unresolved.

### Source research follow-up

[Unresolved candidate documentation search (18 candidates)](docs/research/2026-12-23-unresolved-candidate-search.md): supplemental third-party integration and publisher-page observations; no new candidate admitted. Confirmed native 2160p remains 0/38. Research gate remains blocked; no application implementation.

### Parallel open-source research

[Open-source comparison and direct source contracts](docs/research/2026-12-23-open-source-parallel-review.md): Just Player implementation evidence, Media3, Jellyfin, PeerTube, VLC, Nova, Kodi and mpv references. PeerTube and Jellyfin are separately documented source-platform options, not validated original FMHY candidates. No app coding or dependency adoption; native 2160p remains 0/38 for the selected sites.

[Parallel open-source research II](docs/research/2026-12-23-open-media-contracts.md): five more repository metadata checks, pinned ArchiveStream API/selector/native-player code inspection, two additional documented media interfaces (Internet Archive and Wikimedia), Blender 4K HDR reference film. Original 38-site native gate remains unverified; no application implementation.

[Parallel research III — UHD reference assets](docs/research/2026-12-23-uhd-reference-assets.md): pinned Renesas test media blob inventory, open-film dimensions and proposed cinema-quality classification. Direct media retrieval failed; strict full-UHD gate and 0/38 original-source result unchanged.

[Parallel research IV — device profile and source recheck](docs/research/2026-12-23-device-profile-and-source-recheck.md): pinned Jellyfin capability-profile inspection and open Media3 HDR-selection issue; proposed premium-playback regression criteria. Original source verification remains 0/38; no application coding.

[Source evidence decision](docs/research/2026-12-23-source-evidence-decision.md): current FMHY scoring verified and third-party RiveStream Android TV WebView architecture confirmed from pinned source. Original-source implementation is NO-GO on current evidence; research blocked, not passed. Reopen on new direct media evidence. No application code.

[Official native test vectors and execution readiness](docs/research/2026-12-23-official-native-test-vectors.md): verified Google 4K/60fps demo entry and Axinom clear UHD multitrack reference documentation, rechecked network and Android environment blockers. Original 0/38 gate unchanged; no application coding.

[Source-only priority decision](docs/research/2026-12-23-source-only-priority.md): owner directed all research to original-source feasibility first; 0 admitted, 3 documentary follow-up candidates, 7 insufficient documented approaches, 28 unresolved. No unrelated player research or application coding until the source gate is resolved.

[Expanded source evidence](docs/research/2026-12-23-expanded-source-evidence.md): 29 additional explicitly 4K-labeled groups from owner-supplied list, combined 67 row groups (not independent backends). Original 0/38 and expanded 0/29 native playback admission; CinemaOS client repository corroborated, Stellar/frameXTV documented iframe interfaces. Source-only gate remains blocked; no implementation.

[Movi47 APK static evidence](docs/research/2026-12-23-movi47-apk-static-evidence.md): native Media3 calls confirmed in supplied APK, along with app-owned WebView calls. Group 61 is statically corroborated, not admitted; 0/67 verified native UHD sources. No APK or third-party code published.

[CinemaOS pinned source audit](docs/research/2026-12-23-cinemaos-native-source-audit.md): 17 files inspected; native Media3/MPV and multi-source abstractions confirmed, full distribution WebView reference and dynamic loader identified. Group 54 remains unadmitted; 0/67. No code adoption or runtime test.

[CinemaOS provider deep review](docs/research/2026-12-23-cinemaos-provider-deep-review.md): 17 additional pinned files, 41 upstream test annotations (not run), eligibility versus live availability and flavor-specific plugin policy verified. Personal-server paths and generic addon contract are separate from original-source admission; 0/67 unchanged.

[Nuvio upstream and public addon contract](docs/research/2026-12-23-nuvio-upstream-source-contract.md): pinned upstream hash comparison, live official example manifest retrieved, static stream JSON parsed; no live stream response or original-source admission. 0/67 unchanged.

[Cross-platform source contract review](docs/research/2026-12-23-cross-platform-source-contract-review.md): pinned NuvioMobile source abstractions and CinemaOS Desktop README, no independent CinemaOS media contract established. 0/67 unchanged; no application implementation.

[Expanded publisher recheck](docs/research/2026-12-23-expanded-publisher-recheck.md): watched TV/phone app distribution confirmed, distinct Movi47 phone build documented; no independent media contract or new admission. 0/67 unchanged.

[Watched APK review](docs/research/2026-12-23-watched-apk-static-review.md): two owner-supplied APKs statically scanned (56,970 code-bearing methods); HLS factory construction and WebView invocations present. Nexa remains in technical research with permission status separate. 0/67 admitted.

[Three-APK call graph](docs/research/2026-12-23-apk-call-graph-evidence.md): whole-DEX declared-target analysis of three supplied binaries, 557760 unique internal edges, documented WebView/HLS association and limitations. No live source admission or application coding.

[Consolidated source admission register](docs/research/source-admission-register.md): 67 unique source groups, 11 primary evidence categories, 8 documented iframe paths incompatible with the native requirement; 0/67 admitted. Underlying matrices retain historical observations. Reopen on materially changed evidence.

[CinemaOS native engine deep review](docs/research/2026-12-23-cinemaos-native-engine-deep-review.md): pinned 33-file targeted review, dual-engine recovery, RAM budget, DV and premium audio policies, quality-selection limitations and 54 inspected test annotations (not run). Source admission unchanged at 0/67.

## Household profile scope amendment — 2026-12-23

Owner explicitly requires multiple profiles because four household members may watch. This supersedes the single-user restriction in VID-POL-001, not the private-household, native playback or source-first restrictions. Support at least four independent named profiles; four is a minimum use case, not an approved hard cap. Proposed implementation: local profile selection, isolated watch history/resume state, favorites/watchlists, watched episodes, language/track and UI preferences; optional PIN as a design proposal, not an owner-mandated feature. Keep hardware-specific playback capabilities and output settings device-local. Cross-device synchronization, simultaneous remote sessions, cloud accounts, parental-control policy and a backend are not authorized by this amendment alone. The subsequent VID-SCOPE-001 approval explicitly authorizes automatic household phone/TV synchronization and remote control; no public backend or cloud account is implied. No application implementation yet; source admission remains 0/67. Future acceptance should verify isolation across profile switches, playback persistence and profile-specific deletion.

## Scope amendment A01 — AVR and Jellyfin (2026-12-23)

The owner requires original bitstream passthrough to an AVR and limits personal-server delivery to Jellyfin for now. Plex and Emby are deferred. See the canonical [feature scope v1.1](docs/project/feature-scope-v1.1.md), F-017, F-022 and F-088. The 91 feature IDs, other priorities and source-first restriction remain unchanged. No AVR or Jellyfin runtime acceptance claimed.

[91-feature Ephyra gap assessment](docs/project/ephyra-feature-gap-v1.1.md): pinned targeted code/documentation review; all 91 IDs mapped, no completed runtime requirements, AVR and independent source gaps remain. No app import or source admission.

[Native output and dependency pre-import review](docs/project/ephyra-native-dependency-audit.md): EP-01 TLS validation disabled in upstream MPV configuration, EP-02 Direct Play versus AVR output distinction, EP-03 route capability gap, dependency and identity checks, exact upstream CI job metadata. No code imported; source gate unchanged.

[Server-independent architecture assessment](docs/project/ephyra-source-independent-architecture.md): pinned 18-file targeted review, concrete startup/profile coupling and proposed local-profile/source boundaries; source-first gate unchanged, no implementation or binary logo upload.

[Baseline import handoff](docs/project/bootstrap-handoff.md): tested local atomic import package; live GitHub binary/tree transfer pending network access. No source admission or implementation claim.

## VID-CI-001 — Hosted CI authorization (2026-12-23)

Owner authorizes free standard GitHub-hosted runners for this public repository. [Runner policy and baseline workflow](docs/project/hosted-runner-policy.md). Supersedes prior no-hosted-CI restrictions for eRKVISION only. No paid/larger runners or local self-hosted attachment. Physical AVR/HDR and source admission remain separate.

## Approved brand artwork

![eRKVISION — BEYOND THE SCREEN](assets/branding/erkvision_beyond_the_screen.png)

![eRKVISION application icon](assets/branding/platinum_e_orbit_app_icon.png)

[Hosted baseline and branding evidence](docs/project/hosted-runner-results.md): original PNGs committed, upstream phone/TV assembly and unit-test tasks succeeded, separate branded debug preview branch and CI started. Full feature implementation and device acceptance remain pending.
