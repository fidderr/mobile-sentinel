# Changelog

All notable changes to **mobile-sentinel** are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project aims to adhere to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Pre-1.0, on-disk formats (StateStore / ContextStore JSON, job files) ship as a
single clean migration — no back-compat shims. Uninstall/reinstall on a format
change.

## [Unreleased]

## [0.8.1] - 2026-12-01

### Fixed

- **The ring asks for the audio focus again while it plays without it.** A ring starts from a receiver, and Android 15 refuses the focus request of that first moment ("Focus request DENIED"): the service has no while-in-use yet, which Android 15 requires for the focus. It gets it when `startForeground` is called again with the app's screen up, so other audio kept playing over the alarm for the whole ring. The service now asks again on every tick and 300 ms after each `startForeground`, until the focus is granted. Other Android versions grant it at once and are not affected.

## [0.8.0] - 2026-12-01

**Breaking: the ring service is a system-exempted foreground service, not media playback.** Google Play rejected an app for
declaring `mediaPlayback`: that type means playback the user starts, and an alarm that rings by itself is not that. Android names
`systemExempted` for apps that hold `SCHEDULE_EXACT_ALARM` or `USE_EXACT_ALARM` and use a foreground service to continue alarms,
and Play does not apply its user-initiated check to it. There is one form, with no switch.

### Changed

- **`SentinelForegroundService` has `android:foregroundServiceType="systemExempted"`** and the `foreground_service` capability adds
  `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` instead of `FOREGROUND_SERVICE_MEDIA_PLAYBACK`. On Android 14 and up the service passes
  `FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED` to `startForeground`; below, the call is the same as before and the older Android
  versions take the type from the manifest (Android 9 to 13 do not know the flag and run the service in the foreground as before).
- **The Cargo feature `foreground-service` now brings in `exact-alarm`** (`foreground-service = ["ring", "exact-alarm"]`), so a
  build with the ring service always has the exact-alarm capability and both of its permissions: Android refuses the type to an app
  without them. `wake-lock`, `firing-audio` and `firing-vibration` bring it too. A host that used `foreground-service` without
  `exact-alarm` now also gets `SCHEDULE_EXACT_ALARM` and `USE_EXACT_ALARM` in its manifest.
  The same holds when the build tool is called with an explicit capability list: `foreground_service` brings `exact_alarm`.
- **The ring notification asks to be shown at once** (`FOREGROUND_SERVICE_IMMEDIATE`, Android 12 and up). The system holds a
  foreground service's notification back for about 10 seconds, except for a few types (media playback is one) and for
  notifications that ask. With the new type the ring's notification came late: on Android 14 to 17 an emulator run of the host's
  "notification stays in the list while it rings" check failed on its first try.
- The device smoke app's manifest names the new permission.

### What a host does

- Its manifest permissions change as above (nothing to write by hand when the build generates the manifest).
- In the Play Console (App content, Foreground service permissions) the media playback entry goes; use the system exempted
  (alarm) option. `USE_EXACT_ALARM` is for apps whose main function is an alarm clock or calendar; a host that does not qualify
  needs the user to grant `SCHEDULE_EXACT_ALARM` before a ring on Android 14 and up, else Android refuses the service
  (`ForegroundServiceTypeNotAllowedException`, logged as `startForeground failed`).

### Tests

- `registry.rs`: the ring service's permission is `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` with no media playback anywhere, its module
  manifest says `systemExempted`, and every feature that needs the ring service brings the exact-alarm capability and permissions.
  A Robolectric test checks the type passed to `startForeground` on Android 14 and 16.

## [0.7.2] - 2026-11-26

Android 9 (API 28) works as a host's `min_sdk`: the places where a call is newer than Android 9 have fallbacks and tests, saving
to Downloads asks for the storage permission there (and says when Android will no longer ask), and the lint, the unit tests and a
device smoke test cover it. Additive API only (`health::applies`, `share::downloads_permission_missing`,
`share::downloads_permission_blocked`): a patch release.

### Tests

- **Android 9 is tested on its own framework and on a real runtime.** Every Robolectric test that ran at Android 8 or at Android 13 alone now
  also runs at API 28 (the ones about a newer behaviour stay where it exists). New tests for each version branch: saving a file below
  Android 10 (the Downloads folder, the storage permission asked for and never waited for, on any thread, and the query that names it), the kiosk lock's bars and key guard (also after a window call the phone lacks) below
  Android 11, the recorder below Android 12; the existing ones for exact alarms and the vibrator below 12 and the notification
  permission below 13 run at 28 too. Each fails when its fallback is taken out.
- **Every module is loaded on Android 9 and on Android 16** by one shared test (`android/ci-check/shared-tests`) that is compiled into
  the tests of all modules: all classes link, and every component of the merged manifest is a class that loads. Lint stays at
  minimum 26 for every module.
- **A device smoke test** (`android/ci-check/smoke`, CI job `device smoke`) runs on an Android 9 (API 28) emulator and on the newest
  (Android 17, API 37.2): an exact alarm is armed and fires, the ring service runs in the foreground and plays, vibration and audio
  calls return, a file is saved to Downloads, the kiosk lock applies to a window, and a window opens over the lock screen. Locally:
  `bash android/ci-check/smoke/ci/run.sh` on a connected device after `assembleDebugAndroidTest`.

### Fixed

- **The kiosk's window set-up no longer stops at a call the phone does not have.** `engageOn` (immersive mode, lock-screen
  flags, keeping the alarm out of Recents) caught `Exception`, which does not stop a `NoSuchMethodError`; one call that slipped past
  a guard would have ended the app's process and skipped the rest of the set-up, the key guard included. It now catches `Throwable`.
- **Saving to Downloads on Android 9 and below asks for the storage permission, and never waits for the answer.**
  `share::save_to_downloads` there copies into the public Downloads folder, which needs `WRITE_EXTERNAL_STORAGE` (the share
  capability declares it up to API 28), and nothing asked for it, so the save failed with "Permission denied". The capability
  now asks through the resumed activity and the call fails at once; the next call, after the person allowed it, saves. It does
  not wait for the dialog on any thread: the dialog pauses the activity, and a caller on the thread of the native UI (which is
  not the Java main looper) would have held the app's `onPause` for the whole wait. Android 10 and newer are unchanged
  (MediaStore, no permission). The lint gate (`lintDebug -PsentinelMinSdk=26`) also passes at 28 and 29; a call newer than the
  minimum without a guard (checked with `MediaStore.Downloads` at 28) is an error.

### Added

- `health::applies(check) -> bool`: whether a check exists on this phone. The "kept when unused" setting is there from Android 11;
  below it the report says it is fine (nothing can be wrong), and an app that lists every check showed an "OK" for a setting the
  phone does not have. An app lists the checks that apply. Always `true` off Android. `HealthReport` is unchanged.
- `share::downloads_permission_blocked() -> bool`: the last failed `save_to_downloads` found the storage permission missing and
  Android will no longer ask for it (the person chose "never ask again", so a request shows no dialog): the only way is the app's own
  settings page (`permissions::open_app_settings`). The capability remembers in its own preferences that it asked once, and a save
  that finds the permission missing, an earlier ask and no rationale says blocked instead of asking again. Android 9 and below only,
  `false` elsewhere. Additive. It can also be `true` for a dialog that was never answered or a permission taken back in Settings
  (no public API tells these from "never ask again"); the host then opens the settings page, where the person can still allow it.
- `share::downloads_permission_missing() -> bool`: whether a failed `save_to_downloads` is failing for want of the storage
  permission (Android 9 and below, not granted), so the app can say "allow storage access, then save again". Always `false`
  elsewhere. Additive: a patch release in 0.x.

## [0.7.1] - 2026-11-24

### Fixed

- **The ring screen came up late or not at all on Android 14 and 15** when the app's main process was cached (in the background, not yet
  frozen) at the alarm: the sound and the banner came, but the app heard of the ring only when the person opened it. The guardian's
  `JOB_HEADS_UP` broadcast went to a receiver registered at run time, which Android 14+ queues for a cached app. The receiver is now
  `SentinelJobHeadsUpReceiver`, declared in the jobs manifest, which the system does not queue.
- **The guardian now checks that its heads-up was taken up.** Two seconds after it sends `JOB_HEADS_UP`, with no sign from MAIN (the
  receiver leaves one per job in `sentinel/headsup/`), it starts the app's screen itself and sends the heads-up once more, once, as it does for a dead MAIN. Whatever
  holds the broadcast back in future, the ring no longer ends up as sound without a screen. Before the first unlock after a boot it looks at nothing: no screen can start then, and the ring service asks for the unlock. MAIN's receiver starts a job's screen
  at most once in three seconds, and Rust already treats a heads-up for a ring that is firing as a re-engage, so a late second
  heads-up does no harm. A debug build with the file `sentinel/debug_hold_heads_up` ignores one broadcast, for device tests.
- **A ring resumed by the watchdog is never without one.** The alarm receiver arms the next watchdog before it resumes the ring, and the
  ring service arms it when it starts instead of at its second tick: a kill of the alarm process in the first second left only
  Android's own service restart, whose delay grows to 40 s. A debug build with the file `sentinel/debug_die_after_watchdog_resume` ends the alarm process once, right after the watchdog asked for the resume, so a device test can hit that moment.
- `SentinelBridge.nativeOnAccelerometerData` was registered with the JNI signature `(DDD)V` while Kotlin declares `(DDDJ)V` (the sensor
  timestamp added in 0.7.0). `RegisterNatives` failed with a warning at every launch and the method was found by name instead. A test now
  compares every registered signature with its Kotlin declaration.

## [0.7.0] - 2026-11-20

### Changed

- **Breaking:** `AlarmKit::set_reminder` takes a `ReminderSound`: `Silent` (as before) or
  `Notification`, which uses its own channel with the phone's notification sound.

### Added

- **`haptics::vibrate_waveform(timings, amplitudes)`**: a vibration pattern with a strength (0..=255) per segment. Without amplitude
  control on the vibrator it plays the timings at fixed strength.
- **Squat counter.** `sensors::start_squat_counter()`, `squat_count()`, `reset_squat_count()`, `stop_squat_counter()`: a repetition
  detector in Rust (gravity low-pass, vertical linear acceleration, a down/bottom/top lobe state machine, depth by double integration,
  rotation and jolt rejection) next to the shake counter. `sensors::SquatDetector` and `SquatConfig` are public: pure, taking
  `(t, x, y, z)` samples. The accelerometer callback now passes the sensor event's timestamp (`SentinelBridge.onAccelerometerData` and
  the JNI export take a fifth, `Long`, argument), and `startAccelerometer()` keeps its one listener when called twice.
- **Accelerometer recorder** for tuning: `sensors::start_recording(path)` / `stop_recording()` write every raw sample to a CSV.
  `tests/fixtures/squat/*.csv` (synthetic ones plus any recording with an `# expect:` line) are run through the detector by
  `cargo test`. See `docs/SQUAT_TUNING.md`.
- **Contract test for JNI parameter lists:** `external_signatures_match_the_rust_exports` compares the number and primitive types of
  every Kotlin `external fun` with its Rust export (a changed signature used to compile on both sides and crash on the phone).
- **Kotlin tests.** JVM tests (JUnit 4, Robolectric 4.18.1) for alarm arming, the boot replay, the alarm receiver, the ring service,
  the vibrator, permissions and the version guards, run across Android 8 to 16 with `gradle -p android/ci-check testDebugUnitTest
  -PsentinelMinSdk=26` (needs a JDK 21 for Android 16). `tests/kotlin_contract.rs` checks every JNI `external fun` against its Rust
  export and pins the ring plan JSON in `tests/fixtures`, which the Kotlin tests read.
- **Fixed:** an unset `activity_fqcn` (JSON null) was read as the class name "null" by Android's `optString`, so a ring without an
  app screen got a notification pointing at a screen that does not exist. `SentinelCompat.optString` reads null as missing.
- **Apps can run on Android older than 12: `min_sdk` in `sentinel.toml` now reaches every Kotlin module.** The
  modules took a fixed `minSdk = 31`, so the manifest merger refused an app with a lower minimum. `build_sentinel`
  passes the app's `minSdk` to Gradle as `-PsentinelMinSdk`; a module without it keeps 31, so an app that sets no
  `min_sdk` is unchanged.
- **Guards for every call newer than API 26.** `SentinelCompat` (core) holds the version differences: exact alarms
  need no permission below Android 12 (`canScheduleExactAlarms` threw NoSuchMethodError there, so alarms were never
  armed), `Vibrator` instead of `VibratorManager`, window flags instead of `setShowWhenLocked`/`setTurnScreenOn`
  below 8.1. The kiosk's bars are hidden with `systemUiVisibility` below Android 11 (the insets controller threw an
  Error that `catch (e: Exception)` does not catch). Also guarded: `isBackgroundRestricted` (28),
  `isAutoRevokeWhitelisted` (30), call audio routing (31, the speaker switch before), foreground service types (29),
  `getParcelableExtra` (33), `MediaRecorder(Context)` (31), `Activity.display` (30). `saveToDownloads` copies into the
  Downloads folder itself below Android 10 (it needs the storage permission there).
- **`permissions`: `POST_NOTIFICATIONS` below Android 13.** There is no such permission there: `status` says whether
  notifications are on, and `request` opens the app's notification settings when they are off, instead of a dialog
  that never comes.
- **CI lint gate.** `gradle -p android/ci-check lintDebug -PsentinelMinSdk=26` fails on a new unguarded call
  newer than API 26 (`NewApi` is an error).

## [0.6.0] - 2026-11-14

### Added

- **`diag`: a rotating diagnostic log for bug reports.** `diag::log(tag, message)` appends a timestamped line to
  `<files>/sentinel/diag.log`; at 256 KB it becomes `diag.1.log` and the older one goes, so the log never
  exceeds 512 KB. `diag::read()`, `clear()`, `tail()`, `lines_since()`, `device_summary()` (maker, model, Android
  version, language, time zone; no identifiers). Panics (`panic_log`) are written to it as well as to
  `last_panic.txt`. `HealthReport::summary()` lists every check as ok or BLOCKED.
- **`share::email(to, subject, body, attachments)`**: composes a mail in the user's own email app
  (`ACTION_SEND_MULTIPLE`, files through the share FileProvider). Nothing is sent by the SDK and no internet
  permission is involved; `Err` when there is no email app. The app declares `<queries>` for
  `SEND_MULTIPLE` + `message/rfc822`. `share::open_url` also takes `market://` addresses.
- **Android declarations in `sentinel.toml` (`[android.declare.*]`): no manifest XML in an app.** With
  `generate = true`, `build_sentinel` renders `AndroidManifest.xml` and the `res/xml/` files from
  tables: `permissions` and `[[android.declare.permission]]`, `feature`, `application`, `activity`,
  `activity_alias`, `service`, `receiver`, `provider` (any attribute, intent filters with data,
  meta-data, properties, `layout`, URI permissions), `queries`, `uses_library`, `define_permission`,
  `network_security`, `resource_xml` and `element` (any other resource or manifest element as a tree).
  `count` + `{i}` repeats a component (a process pool needs no generator script). Generated resources:
  device admin policies (all nine selectable), accessibility config, FileProvider paths. Presets on the
  same tables: `work_profile` (profile owner), `boot_start`, `process_pool`. The build adds the
  permissions the declarations need (`FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_<TYPE>`,
  `RECEIVE_BOOT_COMPLETED`, ...), warns about what Google Play reviews and refuses invalid
  combinations. The classes of components whose code is Rust come from the existing `lib` / `rust_lib`
  mechanism. `manifest = ...` keeps working (last resort); an app without `[android.declare]` renders the
  manifest it always did (snapshot test). New dependency: `toml`. See the README section "Declaring
  the manifest".

- **`display::set_preferred_frame_rate(PreferredFrameRate)`** (`Default`, `Highest`, `Rate(hz)`),
  opt-in, for apps with a native (non-WebView) window that the platform keeps at 60 Hz. It sets
  the Activity window's `preferredDisplayModeId` to the fitting mode at the current resolution
  (plus `preferredRefreshRate`; API 23/21, the SDK's minSdk is 31) and re-applies it whenever an
  Activity resumes. `Surface.setFrameRate` (API 30, change strategy API 31) and
  `ANativeWindow_setFrameRate` need the app's own surface, so they stay with the app;
  Android ignores `preferredRefreshRate` for surfaces that use them. Apps that do not call it
  are unchanged. Returns `false` on host.
- **`display::font_scale()`** (the phone's font size setting as a factor) and
  **`display::animations_off()`** (the phone's animation scale is off), for UIs that size text
  themselves or follow the system's reduced-motion option.
- **`scanner::scan_for(limit)`**: as `scan()`, and the camera screen closes itself after `limit`, as
  Back would (nothing scanned). The scanner keeps the time, so it holds while the app's own screen is
  covered by the camera. `scan()` is unchanged.
- **`build_sentinel --project <dir>`**, and `project = "<dir>"` in `sentinel.toml` (the flag wins).
  An app that does not generate its Android project with Dioxus names the Gradle project to
  build, relative to the current directory. Without either, the project under `target/dx` is
  found as before.

### Changed

- **Build tooling is host-side only: new `build` Cargo feature.** The `build` module (host project
  generation, declarations, registry, helper) and the `toml` dependency are compiled only with
  `--features build`, which `build_sentinel` requires (`required-features`). An app's library no longer
  contains any of it. The capability list in the `.so` stays (`capability_info`, always compiled).
  Breaking for whoever runs the tool: `cargo run --manifest-path <sdk>/Cargo.toml --features build
  --bin build_sentinel`. The `mobile_sentinel::prepare_android_project*` and registry re-exports
  need the feature as well. README: now introduced as a cross-platform SDK, Android first.
- **`build_sentinel` finds the capability list in the `.so`** (`build::embedded`, the string
  `mobile-sentinel-capabilities:v1[...]` exported from the library) instead of scanning `./target`, which
  silently gave no capabilities when `CARGO_TARGET_DIR` pointed elsewhere. Libraries from an older
  mobile-sentinel still fall back to the old scan.
- **Gradle runs with its daemon, build cache and parallel execution** (no more `--no-daemon
  --no-build-cache`), and the generated host's `gradle.properties` turns on the build and configuration
  caches. A rebuild with a new `.so` goes from about 40 s to about 4 s.
- **`legacy_jni_packaging = true` applies to APKs only**; a `--aab` build ignores it (Play decides).
- README: how to make a release build smaller (`panic = "abort"` and what it does to `wake_hook!`).

### Fixed

- **`generate = true` with `native_lib`: no duplicate `launchMode`.** The generated NativeActivity manifest
  named `launchMode="singleTask"` and build_sentinel then added `singleInstance`, so the manifest merge
  failed on the duplicate attribute. The generator leaves `launchMode` to build_sentinel.
- **A NativeActivity host has a JavaVM and a class loader.** Android loads such an app's library
  through the activity, not `System.loadLibrary`, so `JNI_OnLoad` never ran: every capability
  logged "no JavaVM available" and e.g. `permissions::status` reported Denied for a granted
  permission. Without a cached VM the JNI layer now takes the VM from ndk-context, and the class
  loader of its context object (the Application), so `com.mobilesentinel.*` lookups work from a
  natively attached thread. Because Android only finds a `native` method by name in a library
  `System.loadLibrary` loaded, the Kotlin `native` methods (Back, sensors, boot, battery,
  network, jobs) are now bound to their Rust functions with `RegisterNatives` (looked up with
  `dlsym`) when that fallback runs; Back handling (`foregrounding::on_back`) logged "No
  implementation found" in a NativeActivity app before. The wake hook after a boot still loads
  the library as `SentinelBridge.nativeLibraryName` (default `main`), so a native host should
  name its library `main` for that path.
- **A native (non-Dioxus) host gets the right Activity.** `get_activity()` took the Activity from
  ndk-context, which a host built on android-activity (Slint, for one) fills with the
  Application, so `media_picker` and `accessibility` handed their Kotlin the wrong object. It now
  asks the Kotlin `SentinelActivityTracker` for the resumed Activity, and uses the ndk-context
  pointer only while none is resumed.

## [0.5.0] - 2026-11-11

A minor version: `AlarmClassConfig` and `FireRequest` gain fields. A phone that restarted and
was not unlocked yet: an alarm asks for the unlock there, and no longer for the backup screen's
holds.

### Added

- **The unlock screen** (`SentinelUnlockActivity`). From a boot until the first unlock Android
  starts no screen that needs storage which is still closed, and a screen in a WebView always
  does. An alarm that rings then, with its own sound as before, now shows a screen of the
  platform that says so and has one button for Android's own unlock. Nothing on it ends the
  ring: the app's screen takes over the moment the phone is unlocked.
  `AlarmClassConfig::unlock_text` and `unlock_button` are its words (the platform's own, in
  English, when empty), and `unlock_quiet_secs` is how long the ring may be quiet after the
  button. It is back, with the screen, on a phone that is still locked after that.
- An app whose activity is `android:directBootAware` is started before the first unlock as at
  any other time (`SentinelBoot.screenCanStart`).

### Changed

- **The backup screen is only for a UI that keeps failing.** It used to come up on a locked
  phone as well, so every app with `backup_holds` got a hold challenge there, whether that
  suited it or not. An app that wants no backup screen at all leaves `backup_holds` at 0, as
  before.
- Where an app gives no text, the ring's notification and channel show the app's own name
  instead of "Alarm" and "Alarms".

### Fixed

- After an unlock in the middle of a ring, only the backup screen itself started the app's
  screen, and Home had usually ended it by then. The ring went on behind a notification, and
  without the overlay permission nothing could start a screen at all. The unlock screen is in
  front when the phone unlocks through its button, so it may start the app's screen whatever
  the permissions; the ring service and the guardian react to the unlock as well.
- The app's core dying while the phone was locked counted as its screen failing. After two
  rounds the backup screen had the ring for good, also once the phone was unlocked. Until a
  screen can start, the guardian now neither tries nor counts.
- A ring that ended on the backup screen or at its limit could be reported to the app twice:
  once at its start (`StartupReport::ring_ends`) and once by a heads-up that came in during
  that start (`take_ring_ends`). It is reported once.

## [0.4.0] - 2026-11-05

A minor version: `AlarmKit::set_reminder` takes a button, and Android 12 is the floor.

### Added

- Reminders can pop up and carry a button: `ReminderButton` on `AlarmKit::set_reminder`, and
  `AlarmKit::take_reminder_taps` with `ReminderTap::Act` or `Undo`. A tap works with the app
  closed and can be taken back until the ring's time, which brings the first notification back.
- `AlarmClassConfig::firing_banner_over_ui`: `false` takes the loud firing notification and its
  banner down as soon as the app's own screen is up. Some phones (ColorOS) kept that banner over
  the alarm's screen for its whole time. The default keeps the old behaviour.
- `media_picker::shrink_image`: a picture as a JPEG, the right way up, at most so large.
- `network::on_change`, `network::on_radio_active`, `battery::power_state`,
  `battery::on_power_change`, `background_service::wake_in` and `on_wake`: what a messenger needs
  to let the radio rest.
- `secure_storage`: wrap and unwrap with a key the Android Keystore holds.
- `battery::background_allowed` and `kept_when_unused`, and `display::set_secure`.
- `biometric::can_ask_with_screen_lock` and `authenticate_or_screen_lock`.
- `no_backup` in `sentinel.toml`: an app's data stays out of Android's backups and out of a move
  to a new phone.
- `call_service`: a live call and a shown screen that go on outside the app, with Android's own
  screen capture, and a speaker switch for calls.

### Changed

- **Breaking:** `AlarmKit::set_reminder` takes an `Option<ReminderButton>`.
- Reminders pop up, on a new channel: Android does not let an existing channel become more
  important. Still without sound or vibration.
- Android 12 (API 31) is the floor: every module has minSdk 31 and the code for older versions is
  gone.

### Fixed

- Reminders are exact where the app may. Left inexact, Android put them off by up to an hour,
  and one set the night before could come after its ring and be dropped.

## [0.3.1] - 2026-11-04

### Fixed

- `build_sentinel` without `--app` read the capabilities of a release build from the debug
  profile's record, which is whatever the last debug build enabled, possibly weeks old. A
  release from the published crate then lacked modules (`ring`, and with it the build) or
  shipped without ones the app had since added. It reads the record of the profile it builds.

## [0.3.0] - 2026-11-04

### Added

- `window_background` and `window_background_dark` in `sentinel.toml`: the colour of the window
  and the splash screen until the page has painted, which was the theme's white. An app sets
  its page's own colour with Dioxus's `Config::with_background_color`.
- `health::report` and `health::open_settings`: what the phone allows for alarms to
  ring on time, and how to get to where it is changed. `AlarmKit::timing_log` keeps
  a small record of how fast rings were, for testers on other phones.
- `direct_boot = true` in `sentinel.toml`: alarms ring before the first unlock, from
  device-encrypted files. `SentinelBackupActivity` is the alarm's screen then, and
  when the UI keeps failing (`JobConfig::ui_failures_before_backup`); see
  `AlarmClassConfig::backup_holds`.
- `SentinelRearmReceiver`: alarms are armed again with no app open on a boot, an app
  update, a clock or time zone change, through what the app says with
  `mobile_sentinel::wake_hook!`. `AlarmKit::on_wake` is the startup for that case.
- `AlarmKit::install_on_platform`: installs what the platform rings with, so an app
  need not name the Android sink, the sound backend or where the context store lives.
- `AlarmSpec::sound_delay_secs`: vibrate first, then the sound.
- `audio::play_as_alarm`: try out a sound the way the alarm will play it.
- `AlarmKit::snoozed_until`: when a snoozed alarm rings again.
- `home_widget` capability: a home-screen widget with two lines the app sets.
- `icon_background` in `sentinel.toml`: an adaptive launcher icon from a picture.
- `ring_limit_secs` (per alarm, default 30 minutes, `None` = until dealt with): the
  ring service stops an alarm nobody responds to. It counts from the ring's start,
  a touch on the alarm screen, leaving it, the app coming back, or
  `AlarmKit::note_activity`, and a guardian kill of a frozen UI does not count. Rust
  then ends the alarm past the challenge gate; `StartupReport::ring_ends` and
  `AlarmKit::take_ring_ends` tell the consumer.
- `AlarmKit::on_startup` now returns a `StartupReport` and ends rings a reboot
  interrupted (past the challenge gate); a snooze still in the future is kept
  and re-armed. An unchanged alarm is no longer reset to Idle on startup, and
  `update()` with an unchanged spec keeps a snooze in progress.
- `skip_until_unix_ms` (spec + context): skip one occurrence of a repeating alarm.
- `fade_in_secs` (per alarm) and `AlarmClassConfig::min_volume_percent`: the sound
  fades in on the first ring, and the alarm stream is raised to a minimum while
  ringing and restored afterwards.
- `InitConfig::panic_log`: every Rust panic goes to logcat and
  `files/sentinel/last_panic.txt`.
- `jobs::ui_heartbeat()` + `JobConfig::{ui_liveness_timeout_ms, ui_liveness_backoff_cap,
  min_launch_interval_ms}`: the `:sentinel` guardian restarts a frozen UI, and
  throttles launches of MAIN. All policy comes from the job config.
- The Kotlin exact-alarm module records what it armed (`sentinel/armed/`) and the
  boot service replays it after a reboot; it never reads Rust's own files.
- `background_service` capability: a quiet foreground service (type
  `remoteMessaging`, lowest-importance notification) that keeps the app's
  process and connection alive after the UI is closed, restarts after boot or
  an update, posts message/call notifications whose tap hands a string back to
  the app (`take_open_request`), and routes the Back button to the app so it can
  go to the background instead of being destroyed. The host app can implement
  `nativeStart` / `nativeOnBack` JNI hooks. Purely additive.
- `webview_media` capability: declares CAMERA, RECORD_AUDIO and
  MODIFY_AUDIO_SETTINGS so `getUserMedia` works in the app WebView (live
  voice/video calls). Manifest only; no other app's output changes.
- `share::open_url(url)` opens a web address (http/https) in the browser: Android `ACTION_VIEW`, Windows the default browser.
- `background_service::exit_app()` closes the app for real (screen and process).
- `link_scheme` in `sentinel.toml`: clicking `scheme://...` opens the app; the link
  arrives as `take_open_request()` = `link:<uri>` (needs `background_service`).
  Open requests now also survive the process restart described below.
- Back is now always routed to an app that implements `nativeOnBack` (not only while
  the background service is on), so it can close a picture or go back a screen
  instead of the system finishing the activity. Apps without the hook are unchanged.

### Changed

- An app gets what it asked for, also in its bundle. `ring`: what a ring is made of left
  `core` for a module of its own, so an app without alarms does not carry it.
  `build_sentinel` takes out Material, which the Dioxus template adds and nothing here
  uses, and has a release drop unused resources. An adaptive icon stores its picture once.
  A permission that stops below the app's `minSdk` stays out of its manifest. Only the
  modules that use androidx depend on it.
- `health`: the maker's "auto-start" cannot be read, so it is no longer guessed from the
  phone's brand: `boot_signal_missed` says the phone restarted and the signal never came.
- `sensors`: a step shows as it is taken. The step detector reports each one at once; the
  step counter, which hardware batches by seconds, runs beside it so none is lost, and the
  higher count is what `step_count` says. Neither asks for the fastest rate any more.


- **An alarm rings from `:sentinel`, before any Rust runs.** Rust resolves a plan
  when it arms an alarm (a serialized `FireRequest`, carried by
  `ExactAlarmRequest::metadata_json`) and the alarm receiver starts the ring
  service from it. The foreground service, sound and vibration moved out of MAIN,
  so an exit of the UI can no longer stop the sound, and a ring no longer depends
  on the activity being allowed to start. Call `AlarmKit::refresh_ring_plans` after
  changing a runtime config a plan depends on.
- `FiringSink::start_firing` is safe to repeat: it no longer restarts the sound or
  the fade-in. `stop_firing` ends one alarm's ring; the new `release_takeover` gives
  the screen back once none is left.
- The firing watchdog moved from a Rust thread into the ring service. One watchdog
  covers all rings.
- `firing-audio`, `firing-vibration` and `wake-lock` now imply `foreground-service`.
  `SentinelForegroundServicePrimitives` and the `wake_lock` Kotlin module are gone;
  the `wake_lock` capability only declares the permission. `SentinelRing` (core) is
  the command surface.
- `AlarmKit::current_session` answers with the alarm firing longest, so it does not
  change while it rings.

- A job is active while its marker file `sentinel/jobs/<id>.active` exists, instead
  of a status in the job file. Kotlin only creates the marker and Rust alone writes
  the job file, so saving a job while it fires can no longer lose the fire.
- `StartupReport` also lists `missed` alarms and `finished` one-shot alarms.
  `AlarmClassConfig::late_ring_window_ms` (default 15 minutes) sets how late an
  alarm may still ring when its time passed unnoticed.
- Firing keeps the next occurrence armed, so a recurring alarm survives a reboot
  mid-ring without the app being opened.

### Removed

- `install_firing_sink` and `firing_sink`: nothing read what they set. Pass a sink to
  `AlarmKit::install`.
- `AlarmKit::handle` and `AlarmKit::next_fire_time`: `AlarmKit::next_fire` has it.
- `tokio`, `futures-core` and `futures-channel`, which nothing used.

### Fixed

- `keep_event_loop_awake`, for an app to call from its UI's thread. tao on Android loses a wake
  that comes in together with a window event, as when another Activity closes, and a Dioxus UI
  then stands still until something like a touch.
- An exact alarm's broadcast goes through the foreground queue. In the background queue, up to
  Android 13, it waited its turn behind whatever else was going on: 13 seconds right after a boot.
- No banner over the alarm's own screen: the ring's notification does not alert while that screen is
  up. The channel made it a heads-up all the same.
- A ring that comes back (`AlarmKit::resume`) no longer takes the screen from whatever of the app
  is in front, such as a scanner. A new ring still does.
- Kiosk: Recents on a recent launcher got past the lock, because the activity stays resumed behind it
  and only loses the window focus. The activity is brought back for that too, after 1.5 s: a slow
  device's turn of the screen takes the focus for longer than that check first allowed.
- The screen turned off during a ring stopped the alarm's activity, the kiosk brought it back, and
  it sat resumed on a dark screen where its page could not answer: the guardian took that for a
  frozen UI, and two such kills would have handed over to the backup screen. The kiosk leaves a
  target that went with the screen where it is, the guardian does not judge a UI with the screen
  off, and the ring service follows the screen: its notification is quiet while the app's screen is
  up, and loud with its full-screen intent once that has been away for two seconds, which turns the
  screen back on. That also brings the app back after a kill where nothing else may start it. The
  loud notification goes out under a new id: the system only acts on the full-screen intent of a
  notification it sees for the first time, and an update under the old id would have been a banner.
- The ring service killed during a pause stays quiet as long as the process that asked for the pause
  lives. It came back loud, with nothing to quiet it again.
- `display::set_system_bar_color()`, for the bars an app does not draw under up to Android 14.
- `scanner` no longer asks for the lock screen to go away. On a phone with a PIN that put the PIN
  prompt over the camera.
- `scanner`, `media_picker`, `camera`: what was scanned, picked or taken after a minute or two was
  lost, with the activity still open and the app no longer waiting. They wait 30 minutes, and 10
  for a photo.
- `scanner`: cancelling said so twice, the second time when the activity was destroyed. A scan
  started within that moment ended at once, and what it scanned was lost. From Android 13 on Back
  said so only then, which could leave the app waiting for seconds. It says so once, at finishing.
- `display::safe_area_insets` also says how far the keyboard covers the content
  (`keyboard`): an edge-to-edge window does not shrink for it.
- `screen_pin`: `pin` and `unpin` looked for an Activity in the application context, which
  never is one, so they could not work. They use the resumed Activity.
- `biometric`: `authenticate` had the same problem, and would have called a prompt on screen
  a success. It waits for the answer now, and is `Ok` only if the user was recognised.
- `phone`: opening the dialer needs no `CALL_PHONE`, so it is gone, and with it the Play
  review. `is_in_call` reads the audio mode, as the call state wants a permission from
  Android 12 on.
- `secure_storage` is private to the app but not encrypted, whatever the docs said.
- A ring whose processes all died came back without its screen, as on ColorOS when an app
  is swiped away: nothing in the new `:sentinel` was guarding.
- The guardian could stop just as a job became active.
- `background_service` and `exact_alarm` had a class of the same name, so an app could not
  have both.
- A reminder's notification icon was the app's icon, which shows as a blob in the status bar.
- `display`: brightness and keep-screen-on did nothing, since the app context stopped
  being an Activity. A repeated call also saved the override as the original.
- `build_sentinel`: Gradle output of an app's build no longer lands inside this crate.


- Dismissing one of two ringing alarms silenced the other and released the lock.
- A sound that cannot be played no longer means silence: `fallback_sound_uris` and
  `AlarmClassConfig::fallback_sound_id` are tried in turn, also when playback does
  not advance, and if none works the alarm vibrates.
- Alarm vibration uses the alarm usage, so it gets through silent mode.
- The firing notification is `CATEGORY_ALARM`, not `CATEGORY_CALL`, so Do Not
  Disturb treats it as an alarm. An alarm without a label gets
  `AlarmClassConfig::fallback_title`.
- Volume keys are swallowed during the lock (`kiosk_block_volume`) and the minimum
  volume is applied again every second. The level to restore is kept on disk, so a
  killed process cannot leave the phone loud.
- The screen stays on while the lock is on, and API 26 uses the window flags for
  showing over the lock screen.

- A snooze that ran out with the process dead counted as "ended by a reboot" and
  did not ring. Finishing the UI ends the process, so this hit every snooze.
- Re-arming cancelled the exact alarm first; a kill in between lost the alarm. The
  new wake now simply replaces the old one.
- `update` with an unchanged spec no longer re-arms, and a snooze survives a time
  zone change.
- `delete` tore down the whole firing surface even when another alarm was ringing.
- A failed time zone lookup silently scheduled in UTC, moving alarms by hours. It
  now keeps the last known zone, and a zone the database doesn't know (a custom
  `GMT+01:00`) becomes its fixed offset instead of leaving the alarm unarmed.
- An active job with nothing left to ring is dropped. It kept the guardian
  relaunching the app.
- Triggers are serialised: `dispatch_trigger`'s documented lock did not exist.
- The main activity handles all configuration changes itself. A dark-mode switch,
  font-size change or fold recreated the activity, which ends the process.
- The alarm screen froze after a reboot or force-stop mid-alarm: the boot receiver
  ran in MAIN and started the job guardian there, whose liveness check skipped its
  own pid and relaunched the activity ~10x per second. The receiver now runs in
  `:sentinel`, the guardian counts its own process as MAIN, launches are throttled,
  and kiosk/job state older than the current boot is ignored.
- `start_firing` no longer launches the full-screen intent over a visible UI, and
  `on_startup` engages a firing alarm once instead of twice.

## [0.2.2] - 2026-10-16

Never published to crates.io: what it lists ships in 0.3.0.

Media capabilities for messenger-style apps, and the first Windows backends.
Purely additive: no existing function, feature or manifest output changes
(an app with the same features gets a byte-identical manifest).

### Added

- `media_picker::pick_files(mimes, multiple)` → `Vec<PickedFile{path, name,
  mime, size}>`: keeps the original file name, supports several MIME types
  and multi-select. Android (new `pickFilesInfoBlocking`) and **Windows**
  (native dialog via `rfd`).
- `camera::capture_video()` (Android): record with the system camera app,
  returns an `.mp4` path. Copes with camera apps that ignore `EXTRA_OUTPUT`.
- New `recorder` capability (voice notes): `start(dir)`, `level()`,
  `is_recording()`, `stop() -> Recording{path, duration_ms}`, `cancel()`,
  `has_permission()`, `request_permission()`. Android: `MediaRecorder`
  (AAC `.m4a`, declares `RECORD_AUDIO`). **Windows**: `cpal` + `hound` (WAV).
- `share::open(path, mime)` (Android `ACTION_VIEW`, Windows default program)
  and `share::save_to_downloads(path, name, mime)` (Android MediaStore
  Downloads, Windows Downloads folder).
- The `share` capability now declares its own FileProvider
  (`<package>.sentinelshareprovider`, subclass so it coexists with the
  camera provider), so `share::file` works without host setup. It also
  declares `WRITE_EXTERNAL_STORAGE` with `maxSdkVersion=28` for saving to
  Downloads on Android 9 and older.

### Fixed

- The build registry's feature-graph parser treated `dep:` entries in
  `[features]` as features.

## [0.2.1] - 2026-10-16

### Fixed

- `build_sentinel` now removes `android:extractNativeLibs` instead of setting
  it to `false` (AGP warned it "should not be specified" in source manifests;
  for minSdk >= 23 AGP already defaults to not extracting).
- The manifest attribute remover kept the attribute's value and closing quote
  (`landscape"`), which would corrupt the manifest when replacing an existing
  attribute such as `screenOrientation`.

## [0.2.0] - 2026-10-16

Reliability release: a ringing alarm now survives OEMs that kill every app
process at once (verified on ColorOS), plus size and battery work.

### Breaking

- `InitConfig` has a new field `clean_process_exit` — struct literals without
  `..Default::default()` must add it.
- `RecipeError::ChallengesUnsolved` — new variant; exhaustive matches must
  handle it.
- `AlarmKit::dismiss` on a firing alarm with challenges now returns
  `Err(Recipe(ChallengesUnsolved))` until `mark_solved` is called (the gate was
  previously only enforced by the UI).

### Added

- Firing watchdog: while an alarm rings, a separate `<instance>#watchdog`
  exact alarm is kept 6 s ahead (re-armed every 2 s). If MAIN and `:sentinel`
  are both killed (OEM swipe cleaners), AlarmManager wakes `:sentinel` again.
  It never activates a job, so a stale watchdog cannot re-ring a dismissed
  alarm.
- The foreground service reopens the active job's activity when Android
  restarts it after a kill (from `onCreate`; some OEMs never deliver the
  null-intent `onStartCommand`), and a heads-up reaching a MAIN process without
  UI now launches the activity.
- Kiosk: also blocks legacy `KEYCODE_BACK` (OEMs that disable predictive back
  ignore `OnBackInvokedCallback`).
- `display::safe_area_insets()` and `display::set_light_system_bars()` for
  edge-to-edge layouts (Android 15+ / targetSdk 35).
- `InitConfig::clean_process_exit` (default on): a framework `exit()` ends the
  process with `_exit(0)` instead of racing static destructors (the "pthread
  mutex destroyed" native abort when the activity is destroyed).
- `StateStore::change_marker()`: one `stat` to tell whether any record changed.

### Changed

- Real alarms are armed with `setAlarmClock()` (Doze-exempt, shown as the next
  alarm); the watchdog uses `setExactAndAllowWhileIdle`.
- Job and state files are written atomically (unique temp file + `sync_all` +
  rename), including the `:sentinel` receiver's job activation.
- `app_files_dir()` caches its result instead of doing a JNI round trip per call.
- Default log level is `Info` in release builds (`Debug` in debug builds).
- `build_sentinel`: sets `extractNativeLibs="false"` and removes previously
  copied assets that were deleted from the source.
- Non-test locks recover from poisoning instead of panicking.

### Fixed

- `StateStore` docs claimed cross-process write safety; it is single-writer
  per process (as used).

## [0.1.4]

The first documented baseline of the SDK. Everything below describes the surface
as it stands today; subsequent releases will track changes against it.

### Added

- **Feature-gated capability layer.** Each Android capability is its own Cargo
  feature and its own door (`mobile_sentinel::<cap>`): `scanner`, `camera`,
  `haptics`, `audio`, `overlay`, `permissions`, `sensors`, `torch`, `display`,
  `battery`, `screen_pin`, `foregrounding`, `media_picker`, `clipboard`,
  `share`, `secure_storage`, `sms`, `phone`, `network`, `location`, `maps`,
  `biometric`, `device_admin`, `contacts`, `calendar`, `dismiss_guard`,
  `notifications`, `file_system`, `accessibility`. A disabled feature compiles
  no Rust, contributes no manifest permission/component, and wires no Kotlin
  Gradle module; calling it is a compile error.
- **Host fallbacks for every capability** so the crate builds and tests on
  desktop — calls return `SentinelError::PlatformUnsupported` or a safe default.
- **Building blocks**, each its own feature with standalone value:
  - `state-store` — `StateStore<T>`: atomic, per-id, revisioned JSON store.
  - `sound-library` — `SoundLibrary` / `SoundId`: bundled + custom + system
    sound resolution with missing-file fallback.
  - `jobs` — the cross-process Job Guardian (`register_job`, `activate_job`,
    `deactivate_job`, `complete_job`, …).
- **Recurrence engine** (`recipes`) — DST-correct `next_fire` over `Schedule`
  (`OneTime` / `Weekdays` / `Monthly`; `Cron` reserved) with `WeekdaySet`.
- **Snooze policy** (`recipes`) — `SnoozePolicy` with constant / `Linear` /
  `Exponential` / `Custom` escalation.
- **Recipe engine** (`recipes`) — the `Trigger` catalogue, the `Recipe` trait,
  `dispatch_trigger` (enforcing LoadContext-on-every-trigger), the global recipe
  registry, and the typed `ContextStore` (`StateStore<ContextRecord>`).
- **FiringSink seam** (firing sub-features) — the 6-method `FiringSink` trait
  (`start_firing`, `stop_firing`, `pause_audio`, `schedule_exact_alarm`,
  `cancel_exact_alarm`, `system_default_sound_uri`), the `FireRequest` /
  `ExactAlarmRequest` types, `install_firing_sink` / `firing_sink`, and the
  `MockFiringSink` recorder. Split into granular sub-features (`wake-lock`,
  `firing-audio`, `firing-vibration`, `foreground-service`, `exact-alarm`,
  `kiosk`, `full-screen-intent`) bundled by `firing`.
- **AlarmKit** (`alarm-kit`) — a prebuilt recipe wrapper over the engine + firing
  + sound + jobs. `AlarmKit::install`, the full lifecycle (`create`,
  `create_with_id`, `update`, `delete`, `snooze`, `dismiss`, `mark_solved`,
  `pause`, `resume`/`reengage`, `on_startup`, `handle_job_heads_up`), inspection
  (`list`, `get`, `next_fire`, `current_session`, …), and the `AlarmSpec` /
  `AlarmClassConfig` / `SoundResolver` surface.
- **Initialization** — `init(InitConfig)` (logcat logger + SIGABRT crash-loop
  mitigation on Android).
- **Cross-platform callbacks** — `callbacks::on_boot_completed`,
  `callbacks::on_job_heads_up` (no-ops on host).
- **Utilities** — `app_files_dir()` and `AssetExtractor` for bundled-asset
  extraction.
- **`build_sentinel` CLI** — derives the Android manifest permissions/components
  and the set of Gradle capability modules to compile from the exact Cargo
  features the `.so` was built with. Supports `--activity` and, for
  multi-consumer workspaces, `--app <name>`. Warns on policy-sensitive
  capabilities.
- **Two-process architecture** — MAIN (UI + Rust logic + FiringSink) and
  `:sentinel` (a generic, alarm-agnostic job guardian) sharing the filesystem as
  IPC.
- **Documentation** — rewritten `README.md` and a complete API reference at
  `docs/API.md`.

[Unreleased]: https://github.com/fidderr/mobile-sentinel/compare/v0.2.1...HEAD
[0.2.1]: https://github.com/fidderr/mobile-sentinel/releases/tag/v0.2.1
[0.2.0]: https://github.com/fidderr/mobile-sentinel/releases/tag/v0.2.0
[0.1.4]: https://github.com/fidderr/mobile-sentinel/releases/tag/v0.1.4
