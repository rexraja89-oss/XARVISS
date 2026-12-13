# Call Keeper — XARVIS answers family calls (11 Dec 2026)

> **UNDONE on 13 Dec 2026 at Rex's request.** Once Shizuku and Wireless debugging were on, his banking apps refused to
> run (they took the phone for a developer/rooted one). Rex: "undo all the work up to 10 Dec 2026… don't remove XARVIS
> ever". The app code went back to its 10 Dec state (commit 82bcf1d: no `calls/` package, no Shizuku provider, the
> 11 Dec mission media change undone too) in a forward release, so XARVIS and its data stayed. Shizuku was uninstalled
> and Wireless debugging turned off on the S22; Developer options were already on before 10 Dec and stayed as they were.
> Everything below is a **record only**. To bring Call Keeper back, revert the undo commit — but **never Shizuku or
> Wireless debugging again** without Rex deciding it (banking). The last finding (v1.0.485, never tested in a call): on
> the S22 an aimed AudioTrack moves only when it starts, so the in-call music way was never really tried.

**Why:** Rex asked for XARVIS to pick up when a person he names calls a 3rd time within 10 minutes while the phone is on silent, talk with them like a real assistant, and wake him only if it matters. (Background and the people's names are in the private bridge repo / on the phone only.)

**What it does** (`calls/CallKeeper.kt`, pure rules in `calls/KeeperLogic.kt`, `KeeperLogicTest`):
- Off by default. Chat: "answer calls from <name> and <name>" (optionally `Name=address`, how XARVIS addresses them), "stop answering calls", "call keeper", "call messages". Names only in prefs `callkeeper` on the phone — never in this repo.
- Built-in Hands (full build) passes every notification from imo / WhatsApp / the dialer to `CallKeeper.onNotice` **before** Board's filter (incoming-call notifications are ONGOING, Board skips those). `KeeperLogic.ring` decides incoming vs missed vs not-a-ring (own outgoing "Calling…", ongoing timers), whole-word name match.
- `Counter`: separate rings per person within 10 min (events < 40 s apart are the same ring). 3rd ring → wait 6 s (Rex may pick up) → `converse`.
- Answer: `Hands.pressAnywhere("Answer","Accept",…)` (swipes Samsung's circle when a click doesn't take); speaker: "Speaker"/"Speakerphone"/"Handsfree"… + `isSpeakerphoneOn`.
- Speak: own TextToSpeech, hi-IN, `USAGE_ASSISTANCE_ACCESSIBILITY` at full volume, Devanagari text, through the loudspeaker → the call's microphone carries it. Greeting introduces itself as Rex's assistant XARVIS.
- Listen: `AudioRecord(MIC)` 16 kHz until 1.3 s quiet (≤10 s). Android lets an **accessibility service** capture alongside a call (developer.android.com/media/platform/sharing-audio-input); `isClientSilenced` is logged to prove it on the phone.
- Understand: WAV → Gemini (`CloudLlm.chatWithImage`, mime audio/wav) with `KeeperLogic.systemPrompt` → JSON {say, intent talk|message|emergency|bye, message}. ≤4 turns.
- Outcomes: message/bye → hang up, prefs "messages" + notification. Emergency, two unheard turns, no brain, Hands off, any exception → `wakeRex`: alarm sound on USAGE_ALARM at max volume (plays on silent; DND is never touched), vibration, ongoing notification "Stop alarm" (`CallKeeper$StopReceiver`), auto-stop after 5 min. **When in doubt, wake Rex.**
- Mission/live steps (QUIET): `calls log` (last 40 lines), `calls answer <name>` (answer what's ringing now, as a test), `calls from …`, `calls off`, `calls status`, `calls messages`.

**Not proven yet:** Answer/Speaker labels in imo and WhatsApp, whether accessibility-stream TTS reaches the caller, whether the mic is silenced during each app's call, echo. First test: someone calls the S22; Claude sends `calls answer Test` and reads `calls log`. Samsung's own "Call assist" (Galaxy AI) exists in Settings too — compare.

**First phone test (11–12 Dec 2026, SIM call from the G-Tab, v1.0.466):** four full rings → the log showed only `missed #1…#4`: Samsung rings in a full-screen in-call window, and the ringing itself never arrived as a notification Hands saw. v1.0.467: `KeeperLogic.ringingScreen` reads the in-call screen (`CALL_SCREENS`, window-state and content-changed events, ≤ every 1.5 s) for a watched name + Answer/Decline; any app's CATEGORY_CALL notification counts too. **Safety net:** a 3rd *missed* call within 10 min (= Call Keeper didn't manage to answer) sounds the wake alarm at once. Also learnt: after the first missed call, the carrier briefly sent the G-Tab's calls straight to voicemail (no ring at all, nothing in the S22's call list); forwarding was off (*#21#).

**Second phone test (12 Dec, v1.0.467):** the ringing screen was seen and the 3rd call triggered, but (1) Samsung's
green answer circle has no label, so "Answer" wasn't found, and (2) the counter counted one 30-second ring as two calls
(it measured 40 s from the ring's start). Since v1.0.468: the counter starts a new call only after 6 s with no ring
report (a "missed" notice belongs to the ring before it), and `answer()` tries in turn: the call notification's own
Answer button (kept from the notification's actions), any Answer/Accept on screen, the headset button
(`KEYCODE_HEADSETHOOK` via AudioManager), then a drag of Samsung's green circle (22%,85% and nearby) — each checked by
the audio mode turning IN_CALL/IN_COMMUNICATION. If nothing picks up, Rex's alarm sounds. If a call is already
connected after the grace (Rex answered), XARVIS stays out. No new permission (ANSWER_PHONE_CALLS would be surest for
SIM calls but a new phone permission risks the install heuristic — see 27-lessons-learned).

**Third phone test (12 Dec, v1.0.468):** counting right, picked up by dragging Samsung's green circle (22%,85%),
speaker on. But the caller heard only ~1 s of a voice, then silence, and both listening turns were `silenced=true,
peak 0`. Reading the log times: the 12-second greeting "finished" within ~3 s and the later prompts took ~0 s, so the
TTS engine stopped speaking once the call was connected (likely its own audio-focus request, which Android refuses
during a call) — not necessarily the echo canceller. And the plain `MIC` source is silenced in a call. Android's
docs (developer.android.com/media/platform/sharing-audio-input): during a voice call "the app can capture audio if it
is an accessibility service"; for an accessibility service, "if the service's UI is on top, both the service and the
app receive audio input". AOSP's rule (as remembered, not re-read here: googlesource is blocked) lets an accessibility
uid that counts as on top capture with VOICE_RECOGNITION or HOTWORD only. Since v1.0.469: each sentence is
synthesized to a WAV file (synthesizeToFile) and played by our own MediaPlayer (accessibility usage, no focus); the
greeting file is made while it still rings; the log says "voice: played X of Y ms (output device type N)". Listening
tries VOICE_RECOGNITION, UNPROCESSED, MIC, CAMCORDER, VOICE_COMMUNICATION in turn (700 ms of zeros or
isClientSilenced = next) and keeps the one that works ("mic <name>" in the log). The brain's JSON now has "heard"
(what she said), logged per turn. Call volume is set to max after pick-up so her voice is loud for the microphone.
Still unknown: whether the phone's own echo canceller removes XARVIS's played voice from the call (if so, next idea:
play through the earpiece while the call is on the loudspeaker, or the reverse).

**Fourth phone test (12 Dec, v1.0.469):** listening WORKS — `mic voice-recognition`, `silenced=false`, peak 4871, and
Gemini wrote down "Hello" / "Hello, Xarvis?". So an accessibility service can hear the caller on the loudspeaker
during a SIM call on the S22 (Android 13), with VOICE_RECOGNITION. The voice problem was never the echo canceller:
the default engine is Samsung's (com.samsung.SMT) and it has no Hindi (`hi-IN=-2`, voice en-US) — the Devanagari
greeting came out as 1.6 s of noise (which the caller did hear through the call) and later sentences as empty files
(44 bytes). And the brain took ~47 s a turn (45-s read timeout on the first model). The alarm rang a few seconds
after the call ended (alarms are quiet while a call is connected). Since v1.0.470: `pickVoice` tests every engine
(Google's first) by writing a short Hindi sentence to a file and remembers the one that works (prefs `voiceEngine`);
none → `KeeperLogic.Lines(roman = true)` + a Roman-letter prompt with an English (India) voice. `calls voice` (mission
step, quiet) re-tests and reports engines, Hindi voices and test sizes. The brain uses `CloudLlm.quickWithAudio`:
`KeeperLogic.callModels` (flash, then flash-lite; no tts/image/live/exp), thinking off (2.5: budget 0; 3.x:
level low), 6 s connect / 12 s read, ≤3 models, the last fast one first; the log says "brain: <model> answered in N
ms". The model list is fetched while it still rings. The loop stops when the call ends (audio mode) → "she hung up"
→ wake Rex (when in doubt). Hang-up wakes the screen first.

**Fifth phone test (12 Dec, v1.0.470):** `calls voice` found Google's engine on the S22 with 8 Hindi voices (local
hia/hic/hid, network hia/hic/hid/hie) and a 50 kB test file; Samsung's SMT has no Hindi. The whole Hindi greeting
played ("played 15872 of 14922 ms"), XARVIS heard Rex (peak 2527), but the brain failed: three fast models one after
another each hit the 12-s timeout (the last was gemini-3.6-flash), 37 s. Rex hung up and called a 4th time; XARVIS
answered that call too after it had stopped ringing, and its fallback drags landed on the lock screen and opened
Samsung's search (Finder, "6"). **Rule since v1.0.471: no press or drag unless a call screen (or a calling app's own
screen) is in front and, for SIM calls, the phone is in RINGTONE mode.** Also since v1.0.471: after Rex's alarm for a
person, her calls ring through without XARVIS for 10 minutes; the brain is a staggered race (`quickWithAudio`: up to
4 models, 1.5 s apart, first good answer wins, 20 s in all; the log lists each model's time or error); 2.x flash
ranks above 3.x for calls (3.x can't turn thinking off; it gets thinkingLevel "minimal"); the audio goes at 8 kHz;
`calls voice` also measures each installed Hindi voice's pitch (`KeeperLogic.pitch`, autocorrelation) and keeps
the deepest as prefs `voiceName`, since XARVIS speaks as a man.

**Sixth phone test (12 Dec, v1.0.471):** `calls voice` measured the S22's Hindi voices: hia 230 Hz, default 260,
hic 260, hie 190, **hid 132 Hz (male) → chosen**. But XARVIS didn't pick up: the S22 is on silent, and on a silent
phone Android never sets the audio mode to RINGTONE, so v1.0.471's "only while ringing (mode)" guard refused a call
that was still ringing on screen. Also ~8 s went on starting the voice and making the greeting before the pick-up
(extra ringing; the carrier sends unanswered calls to voicemail after ~20-30 s). Since v1.0.472: "ringing" means a
call screen (or a calling app's own) in front whose text looks ringing (`KeeperLogic.looksRinging`: answer / decline
/ incoming…) and no call connected; Samsung's screen skips the label search (it has none) and goes straight to the
green-circle drag; the headset-key try is gone (it never answered). The greeting is made ahead — on her 1st/2nd ring
or after `calls voice` — and kept as `files/keeper-greeting-<hash of text|engine|voice>.wav`; on the 3rd call it plays
at once while the engine starts for the replies, and the brain's model list is fetched in the background.

**Seventh phone test (12 Dec, v1.0.472):** the pick-up worked (green-circle drag, ~6 s after the 3rd call began),
speaker on, the ready-made greeting played in full (13.7 s) on the S22's loudspeaker in the male Hindi voice — and
**the caller heard nothing**: a call's echo canceller takes out whatever the phone's own speaker plays (the "one
second of voice, then silence" of tests 3-4 was the canceller catching up). XARVIS's microphone also got almost
nothing that turn (peak 28): earlier "heard" turns were most likely the tester's voice in the room, not the call.
An app can't put sound into a SIM call's uplink (Android keeps that for system apps), but Samsung's own **Bixby
text call** can: its button sits on the S22's ringing screen ("Bixby text call", tappable; also "Answer, Drag right
with two fingers…" / "Decline, …" labels for the circles). Bixby answers, says it is an automated voice, reads typed
text into the call in its English voice, and writes the caller's words on screen (English/Korean speech-to-text
only). **Since v1.0.473, on a phone call that offers it, XARVIS answers with Bixby text call** (press, then the
green-circle drag if it still rings), waits for the text box, notes what's on screen, types a Roman-letters
greeting (`KeeperLogic.textGreeting`: asks her to say "emergency" for an emergency — English words survive the
English speech-to-text) and presses Send; her words are the new lines on screen (`KeeperLogic.callerLines`: not
seen before, not XARVIS's own typing — a 3+-word run of it — not Bixby's own lines, the clock or a status), taken
once they stop changing for 2 s; the brain reads them as text (`quickWithAudio` with no audio,
`KeeperLogic.textCallPrompt`: Hindi/Urdu arrives as sound-alike English words) and XARVIS types its reply. No text
box → hang up and wake Rex. Imo/WhatsApp calls still use XARVIS's own voice (to be tested). The log keeps 80 lines
and writes a ring line only when it changes (a long ring had written 26 identical lines).

**Eighth phone test (12 Dec, v1.0.473):** pressing "Bixby text call" on the ringing screen worked: the screen then
says "The call will be answered automatically to ask the reason for the call. You can …" and shows ONE circle in the
middle — "Bixby text call, Drag right with two fingers to answer call." (541,1901 on 1080×2316) over "Swipe to
continue" (Decline is gone). XARVIS only knew "Answer, …" circles, so it didn't swipe; the fallback drags at 22% hit
nothing and Rex's alarm went off while it still rang. Since v1.0.474 `KeeperLogic.answerCircle` also takes any
clickable "… to answer call" label (never decline/reject), and after the press XARVIS swipes that circle to the right
(as its label says), then up if needed; the text box gets 12 s to appear; the screen is logged after the greeting and
when no words come.

**Ninth phone test (12 Dec, v1.0.475): XARVIS picked up with Bixby text call.** Press → Bixby's middle circle swiped
→ connected in 2 s. The text-call screen (incallui): clock, name, "Voice call" (337,478), "End call" (816,478),
"Type response" box (446,2093, editable, hint "Type response"), "Send" (945,2094); Bixby's opening line and her words
show as bubbles (hers on the left), and three round "S" "Y" "H" buttons sat above the box. Found:
1. **Bixby text call's language was Korean** (its first line "안녕하세요, 텍스트로 전화 받기 중입니다…", her "hello" written "헬로", and
   XARVIS's Roman Hindi read in a Korean voice — Rex couldn't follow it). Set Phone → ⋮ → Settings → Bixby text call →
   Language and voice to English.
2. The 260-letter greeting stayed in the box (Send pressed, Enter too) while Bixby was speaking; a later 110-letter
   message went at once. Since v1.0.476: two short greeting messages, and Send is pressed again each second (≤ 15 s)
   until the box is empty.
3. **The S22 has no internet during a phone call**: Gemini failed in 3 ms ("Unable to resolve host"), and the model
   list fetch waited ~36 s on DNS first — 48 s of silence for the caller. (Also why the live line goes quiet during
   calls, and likely the brain "timeouts" of test 5.) Since v1.0.476 the call runs on a script unless the phone is
   online (`online()`: validated internet); the brain gets 7 s at most (async + timeout), else the script:
   `KeeperLogic.scriptedTurn` — an urgent word (`soundsUrgent`: emergency, urgent, hospital, accident, help, jaldi,
   uthao, jagao, bimar…) → "Theek hai, main Rex ko abhi jaga raha hoon…" + alarm; first message → "Shukriya, main Rex
   ko aapka message de doonga. Kuch aur kehna hai?"; then (or silence) → "Theek hai, main Rex ko sab bata doonga.
   Allah Hafiz." and her words are kept as the message. A bare "hello" (`onlyHello`) isn't a message: XARVIS listens on.
   If she hangs up after speaking, her words are kept (urgent words still wake Rex).

**Bixby text call is Korean-only on the S22 (12 Dec):** Phone → ⋮ → Settings → Bixby text call shows "On", Quick
responses, Voice (Voice 2 / Voice 5 / Add voice) and "This service is available in Korean only." The S22 runs **One
UI 5.0** (Android 13, build S908EXXS2BWA2, Jan 2023, SM-S908E Snapdragon); English came with One UI 5.1, other European
languages later, Hindi reportedly only in One UI 8.5. Its page also says the owner "can't hear" the caller during a text
call (no sound to listen to). Call settings also show "Call display while using apps: Small pop-up" (a call over an
open app is a heads-up without the Bixby button — test with the screen off) and "Wi-Fi Calling: SIM1 On, SIM2 VoIP
preferred". **Next road: Shizuku** (shell rights): a 2026 open project (sparkcyf/android-voice-sip-agent, a cellular ↔
SIP gateway) gets two-way call audio on unrooted phones — Pixel, Motorola, POCO, vivo, a Samsung Galaxy A15 (One UI,
Android 16), MediaTek phones — through Shizuku's shell user ("direct telephony" routing / call-audio interception);
Shizuku must be started again by hand after each reboot; on Samsung, Auto Blocker must be off. A prototype using
Android 13's uplink-injection AudioTrack is device-dependent. `calls voice` now ends with a "Call line" report: whether
the phone lists a TYPE_TELEPHONY output (into a call) / input, all audio devices, and whether Shizuku is installed.

**XARVIS's own line into the call — Shizuku (12 Dec 2026, owner: "Start shizuku"):** `calls voice` on the S22 (v1.0.477)
said "into a call (telephony out) YES, from a call (telephony in) YES" (outputs 1 earpiece, 2 speaker, 7/8 Bluetooth
buds, **18 telephony**; inputs 15 mic, 7, **18 telephony**, 25 remote submix). Shizuku 13.6.0 installed from the Play
Store (XARVIS tapped Install; a sponsored "Phone Cleaner" sits above it — tap the right Install by position).
Developer options were already on. **Wireless debugging needs Wi-Fi** (the S22 was on mobile data; its switch doesn't
turn on without Wi-Fi); pairing needs the owner to type the 6-digit code (never XARVIS). Android 13's shell user holds
CALL_AUDIO_INTERCEPTION, CAPTURE_AUDIO_OUTPUT, MODIFY_PHONE_STATE, MODIFY_AUDIO_ROUTING (AOSP packages/Shell manifest).
Built (v1.0.478):
- `calls/ShellAudioService` — a plain Binder (no AIDL) that Shizuku runs as the shell user (`Shizuku.bindUserService`,
  process `:callline`, non-daemon, version = build number). It nulls ActivityThread.mInitialApplication first, so
  audio is attributed to "com.android.shell" (Shizuku's starter makes an Application from XARVIS's package, whose
  name doesn't match uid 2000). Calls: PROBE, OPEN(mode, rate), SPEAK(pcm) (blocks until the head position has played
  it), HEAR(max bytes) (drains a ≤60-s buffer filled by a 20-ms read thread), CLOSE, ANSWER/END_CALL
  (ITelecomService.acceptRingingCall/endCall as "com.android.shell"), DESTROY = 16777115 (Shizuku's).
  Tracks/recorders are built exactly like Android 13's hidden `getCallUplinkInjectionAudioTrack` /
  `getCallDownlinkExtractionAudioRecord`: AudioTrack.Builder + `setCallRedirectionMode` (reflection) with
  setSystemUsage(USAGE_CALL_ASSISTANT=17); AudioRecord.Builder.setAudioSource(VOICE_DOWNLINK) + `setCallRedirectionMode`.
  **PSTN** (mode 1): FLAG_CALL_REDIRECTION → telephony TX/RX; opened after the call connects (MODE_IN_CALL).
  **VoIP** (mode 2, imo/WhatsApp): the framework's loop-back policies — an injector for recorders with capture
  preset VOICE_COMMUNICATION (the app's mic hears XARVIS) and a players mix for USAGE_VOICE_COMMUNICATION (her voice
  instead of the earpiece) — opened BEFORE answering, since a recorder is routed when it starts. The probe registers
  and drops both VoIP policies with no call (that's the permission check) and asks IAudioService.isPstnCallAudioInterceptable.
- `calls/ShellLink` — client: installed/running/allowed/state, askPermission (Shizuku's own "Allow?" box), connect,
  probe/open/speak/hear/close/answer/endCall; everything fails soft. Manifest: `rikka.shizuku.ShizukuProvider`
  (authority `${applicationId}.shizuku`, INTERACT_ACROSS_USERS_FULL); the provider AAR adds uses-permission
  `moe.shizuku.manager.permission.API_V23` — **keep it**: Shizuku's server sends its binder only to packages that request it.
- `CallKeeper.lineCall` — first choice when `ShellLink.allowed()`: helper warmed up on her 1st/2nd ring; greeting from
  the ready-made WAV (resampled to 16 kHz, `KeeperLogic.resample`); phone call answered through the call service
  (shell), else the usual ways; nothing plays aloud (Tts `loud = false` leaves volumes alone). `lineTalk`: greeting →
  `hearTurn` (100-ms HEAR polls, `KeeperLogic.Ear`: speech > 1200 peak then 1.2 s quiet; 8 s of nothing = didn't speak;
  ≤ 15 s) → online: Gemini with her audio (9-s cap) → JSON turn as before; offline (a phone call cuts the S22's mobile
  data): `KeeperLogic.lineScript` (thanks + "kuch aur kehna hai?", then goodbye) and `afterCall`: her turns joined
  (`joinClips`, 8 kHz WAV, last 5 kept in filesDir/keeper-voice) go to Gemini with `afterCallPrompt` as soon as the
  phone is online (≤ 90 s wait, 40-s cap) → emergency → alarm, else a message; no answer → alarm. App calls log the
  active recorders' sources after answering ("source 7" = voice communication is what the injector reaches).
- Live step **`calls shell`**: Shizuku's state; when not allowed it asks (tap "Allow"); when ready, the helper's probe
  (uid, attribution, the 4 rights, PSTN interceptable, VoIP policies ok/error, audio mode).
- **Setup done on the S22 (12 Dec):** pairing — Wireless debugging → "Pair device with pairing code"; the owner types
  the code into Shizuku's notification (never XARVIS). Start — Shizuku → **Start**; the Starter screen ("Starting with
  wireless adb in port …") needs ~10 s: leaving it after 4 s left Shizuku not running, a 12-s wait gave "Shizuku is
  running, Version 13.5, adb". `calls shell` made Shizuku ask; Allow was tapped on the phone. Live-line lesson: after
  `scroll down` the settings list is still moving — `tapxy` hit "Disable adb authorisation timeout" (on, then off
  again); open pages by their label instead. **After every reboot:** Wi-Fi on → Shizuku → Start (the pairing stays).
- **First probe (v1.0.478):** uid 2000, speaks as shell, all 4 rights yes, PSTN interceptable yes; the app-call line
  failed: "Cannot create injection AudioTrack" / "Cannot create extraction AudioRecord". Cause (AOSP android13-release
  source): the VoIP builders make `new AudioPolicy.Builder(null)`; `policyReadyToUse()` then checks
  MODIFY_AUDIO_ROUTING / CALL_AUDIO_INTERCEPTION through ActivityManager for **Binder.getCallingUid()** — inside the
  helper's onTransact that is XARVIS's app. Fix (v1.0.479): `Binder.clearCallingIdentity()` around every helper call.
  Also, those builders register the policy *before* making the track, so a failure leaves it registered (it only
  routes once its own track/recorder starts, so nothing was disturbed) — now a VoIP failure ends the helper right after
  the reply (`leftPolicy` → `endSoon`; ShellLink rebinds a fresh one), and the probe skips the app-call test when the
  audio mode isn't normal (someone is in a call). AudioTrack/AudioRecord name their owner from
  `ActivityThread.currentOpPackageName()` / `AttributionSource.myAttributionSource()` (uid-based → com.android.shell),
  not from the caller, so only the policy check needed the cleared identity.
- **v1.0.480 probe (no call on):** app-call line "voice in ok, sound out ok" — the identity fix works.
- **Test 10 (12 Dec, v1.0.480, phone call from the test number):** ring #3 → "answered: Android's call service (shell)"
  (acceptRingingCall, at once) → "line (phone call): voice in: ok (device type 18); her voice: ok" → the 13.5-s
  greeting "4 parts; ok, 101% played" → turn 1 heard the caller (peak 9825) → script → after the call, offline → alarm.
  **The caller heard total silence.** Android routed XARVIS's USAGE_CALL_ASSISTANT track to TELEPHONY_TX (device 18)
  and played it, but Samsung's audio HAL didn't put it into the uplink (mode IN_CALL). Hearing the caller
  (VOICE_DOWNLINK + call redirection) works. Samsung's Bixby text call does get its (Korean) voice into calls on the same
  phone — so: **audio reports** through the helper (`dumpsys`, the shell user may run it): `calls dump
  policy|flinger|audio|telecom [regex]` reads one now; XARVIS saves policy/flinger/audio reports 2 s into each line
  call ("line"/"app") and 2.5 s + 8.5 s into each Bixby text call ("bixby"/"bixby2"); `calls dumps` lists them,
  `calls dump N [regex]` reads one. `calls way bixby|line` picks which answers first (to capture Bixby's way).
  `calls shell` now also says whether Android's call-screen audio mode is supported (AudioManager
  .isCallScreeningModeSupported): on Pixel, MODE_CALL_SCREENING is where TELEPHONY_TX feeds the uplink with the mic
  off; the shell user may set MODE_CALL_SCREENING / MODE_CALL_REDIRECT (MODIFY_PHONE_STATE).
- Reading the log over the live line: don't cut at "screen after" (log lines contain it) — pick lines by timestamp.
- **Audio-mode test (`calls way test`, once, phone calls only):** Android 13 documents MODE_CALL_REDIRECT as "a
  telephony call is established and its audio is being redirected to another device" — the mode the call-redirection
  tracks are made for; in IN_CALL the phone's own mic owns the uplink. The helper's SET_MODE asks IAudioService
  .setMode(mode, token, "com.android.shell") — MODIFY_PHONE_STATE makes it the newest privileged request, so it wins
  over Telecom's IN_CALL; MODE_NORMAL (or the helper's death: the token) withdraws it. The test says एक as answered,
  दो in MODE_CALL_REDIRECT (5), तीन in MODE_CALL_SCREENING (4; refused if unsupported), each line reopened after the
  switch and reports saved ("m1".."m3"); the caller says which came through.
- **Audio-mode test result (12 Dec, v1.0.482):** एक (IN_CALL) and दो (MODE_CALL_REDIRECT: "asked for mode 5, now 5")
  unheard; तीन never ran: `inCall()` counted only modes 2/3, so mode 5 looked like the call had ended (fixed: modes
  2–6 are calls). The reports: XARVIS's track (uid 2000, USAGE_CALL_ASSISTANT) played on the **"voice_tx"** output
  (flags NONE) → Telephony Tx in both modes. The S22's policy has a second output to Telephony Tx,
  **"incall_music_uplink"** (AUDIO_OUTPUT_FLAG_INCALL_MUSIC). Bixby text call (the `audio` report's history): Telecom
  keeps IN_CALL and mutes the mic (`setMicrophoneMute() from package=com.android.server.telecom`), Samsung's in-call
  UI (uid 1001) takes USAGE_MEDIA focus and plays, RilServiceModeApp records VOICE_DOWNLINK.
- **In-call music (v1.0.483).** AOSP android13 `AudioPolicyManager::getOutputForAttrInt` (read from LineageOS
  lineage-20.0's copy: googlesource and the aosp-mirror frameworks_av aren't reachable from here): a track gets
  AUDIO_OUTPUT_FLAG_INCALL_MUSIC when its device was set explicitly (setPreferredDevice) to TELEPHONY_TX, its stream is
  MUSIC or its usage VOICE_COMMUNICATION, it's linear PCM and the mode is IN_CALL / CALL_SCREEN / CALL_REDIRECT. Output
  type TELEPHONY_TX needs MODIFY_PHONE_STATE (the shell user has it). Also from AOSP: Android mutes MEDIA/GAME players
  that exist when a call starts ringing (MediaFocusControl, 100 ms after), not ones made later. The helper's OPEN takes
  `MUSIC` (3, usage MEDIA) or `MUSIC_CALL` (4, usage VOICE_COMMUNICATION): the device comes from the hidden static
  `AudioManager.getDevicesStatic`, setPreferredDevice is called before play, and the track is released unplayed if
  `routedDevice` isn't TYPE_TELEPHONY (a call voice must never come out of the loudspeaker). The phone-call line now
  opens `MUSIC` (`calls way linecall` → `MUSIC_CALL`) and mutes the phone's mic (AudioManager.setMicrophoneMute — it is
  Android-wide, so lineCall's `finally` switches it back on, prefs `micMuted` remembers, and `micSafety` unmutes at the
  first notification after a crash/restart). `calls shell`'s probe lists "Telephony output: device N".
- **Sound test (`calls way test`, v1.0.483):** एक `MUSIC`, mic on; दो `MUSIC`, mic muted; तीन `MUSIC_CALL`, mic muted;
  चार MODE_CALL_SCREENING + the call-redirection (PSTN) track. Reports "t1".."t4"; each word logs "heard N ms of her
  side, peak P" (whether XARVIS hears the caller that way). The caller says which words came through.
- **Sound test result (12 Dec, v1.0.483):** एक/दो/तीन never played: "Android routed the track to device type 1 (the
  earpiece), not the call" — setPreferredDevice(telephony) was accepted, but the flinger report shows the track's
  control block flagged CBLK_INVALID (0x204) on its first output: AudioTrack's restore onto the new route failed and
  the track stayed where it was built. चार (MODE_CALL_SCREENING + call-redirection track) played 100% to device 18;
  the caller heard nothing (as in IN_CALL and call-redirect). Hearing works in every mode (downlink recorder). The
  flinger report also shows the in-call music output (I/O handle 85, flag 0x10000) with "Frames written: 1005120" at
  48 kHz ≈ 21 s since boot — Bixby text call's voice, which the caller did hear: that output does reach calls.
  AOSP's TELEPHONY_TX permission check is only MODIFY_PHONE_STATE (+ CALL_AUDIO_INTERCEPTION with the redirection
  flag) and the call-redirection track passed it — so the refusal of the explicitly routed media track is likely
  Samsung's own rule; its reason is in the audio server's log.
- **v1.0.484:** (1) **phone (SIM) calls are not answered** until `calls way phone on` (pref `phoneLine`): her 3rd call
  wakes Rex (alarm) instead of XARVIS picking up into silence; app calls still use the line; `calls way test` still
  runs the sound test. (2) `calls route` — the helper builds media / call-sound tracks, aims them at the telephony
  device and reads where they land, in normal mode and in MODE_CALL_REDIRECT (no call starts; refused while the audio
  mode isn't normal), never plays; returns the audio processes' log lines from those seconds and saves it all as a
  "route-log" report. (3) Reports include **"log"**: `logcat -d -v threadtime --pid=<pid>` for audioserver, the audio
  HAL service (pidof by name) and the helper only — other apps' lines stay out; `calls dump log <regex>` reads it now.
  (4) `calls dump apk <package> <regex>`: the helper runs `pm path`, reads the APK's classes*.dex string tables on the
  phone (`KeeperLogic.dexStrings`) and returns the matching strings — for how Samsung's in-call screen plays Bixby's
  voice into a call. Nothing is copied off the phone.
- **Why एक/दो/तीन never played (12 Dec night, `calls route` on v1.0.484, no call):** setPreferredDevice(telephony) on
  an idle track was "accepted", yet the audio server's log shows **no new getOutputForAttr** after it and the helper's
  own log has no "dead IAudioTrack … from setOutputDevice()" — the S22's AudioTrack doesn't rebuild an idle track when
  it's aimed (AOSP 13 does). It does it Android 12's way: it sets CBLK_INVALID and interrupts (that's the 0x204 =
  CBLK_INTERRUPT 0x200 | CBLK_INVALID 0x04 in the sound test's flinger report — not a failed restore), and the new
  track on the aimed device is built in `start()` (`restoreTrack_l("start")`). So reading `routedDevice` right after
  aiming always shows the old device, and v1.0.483's safety check turned XARVIS's voice away before Android could move
  it. Other facts from the log: Samsung's APM logs verbosely (getOutputForAttrInt with attributes, selectedDeviceId,
  chosen output); a VOICE_COMMUNICATION track gets "Set VoIP and Direct output flags for PCM format" (output 77, flags
  0x8000); MODE_CALL_REDIRECT with no call sets every output's device to NONE for its ~1 s. The in-call screen's code
  (`calls dump apk com.samsung.android.incallui …`) has the strings setPreferredDevice, setParameters and VOICE_TX.
- **v1.0.485:** `musicTrack` builds the track, sets volume 0, aims it, **starts it silent** (nothing written), reads
  `routedDevice` (up to 6 × 100 ms); only on TYPE_TELEPHONY does the volume come up, otherwise it stops and releases
  unheard. `calls route` does the same per track (volume 0, never written) and reports "started silent: on type N ✓".
