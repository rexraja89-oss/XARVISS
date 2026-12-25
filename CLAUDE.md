# XARVIS: notes for Claude

Personal on-device AI assistant for Android, owned by Rex (developer credit: Sajjad Raja). **Before anything else, read `PURPOSE.md` in Rex's private repo `rexraja89-oss/xarvis-bridge` (attach it with add_repo): it is the reason XARVIS exists, in Rex's own words, and every piece of work should serve it. It stays private on purpose — never copy it into this public repo.** Rex isn't an Android developer: explain in plain language, pick sensible defaults, do the work yourself, and give a short summary of what works and what's next.

**This file is kept short on purpose (5 Dec 2026, Rex: "your performance… getting slow").** It used to hold every detail (195 KB, re-read on every turn). The details now live in `docs/notes/` — read the one file for the topic you're working on, not all of them. When you learn something, add it to that topic's file, not here; only standing rules and the index belong in this file.

## Standing rules (Rex's)

- **Release every change without asking** (4 Dec 2026). **Push straight to `main`** (5 Dec 2026): CI on main runs the tests and the build, and publishes the release only if they pass — a broken build is never released. Run the scratch JVM test harness for logic you changed first (see "Local checks"). Notes-only commits (CLAUDE.md, docs/) are pushed on their own: they build nothing. Use `test-*` branches only for install experiments (new permissions). No need to rebuild `test-shield` after each release any more.
- **Engage Rex minimally**: do steps yourself through missions / the live line; ask only for what only he can do (taps Android reserves for a person, reCAPTCHA, passwords, his decisions).
- **When Rex says he is going to "sleep"** (Rex's words, 21 Dec 2026): "Only when I mentioned I am going to \"sleep\" carry on everything yourself, Don't wait for me for anything, except money involved or banking involved or financial decisions involve. Never involve on your own at any financial decisions. money involved or banking involved or financial decisions should most need my approval always everytime." Only after he says "sleep"; at other times, ask him as usual. Money, banking and financial decisions always need his approval, every time.
- **Never** enter patterns, PINs, passwords or codes; nothing with money or banking apps; keys never pasted into chat or reports (`keep ably`-style handovers instead); free brains only (no paid API for XARVIS Code).
- **The S22 is free to use anytime** (19 Dec 2026, Rex: "You can use it anytime even if I am on screens of your or codex."), even while he's on the Claude or ChatGPT/Codex screens; Codex may too (20 Dec 2026). Still look first (`state` or `read`). One of us drives at a time: the phone answers "Codex is driving this phone…; try again in N s" — wait; send `release` when done. **Finish on the home screen** (22 Dec 2026, Rex: "Bring back both mobile on home screen everytime when you finished using it."): end every session on the S22 with `home` then `release`. On the G-Tab finish on the Claude chat instead (26 Dec 2026, Rex: "bring back your screen on g-tab when you finish"), so he sees I am done or need him; keep its screen awake while working. To update the S22: type "update my S22" in the G-Tab's XARVIS chat.
- **Networks** (Rex's words, 21 Dec 2026): "Never Switch off both network at same time even by mistake. It will lead to stop your access to any system immediately and you fail to comply the task in hand. Always make sure another network is working before switching off or restarting the active network, while trouble shooting network issues." So: no Flight mode, never Forget a Wi-Fi network, never reset network settings.
- Only upload recordings Claude made; never toggle Do not disturb in missions.
- Never put personal data in this public repo. Commit messages: no model identifier; end with the session's Co-Authored-By / Claude-Session lines.
- **XARVIS is never for sale** (16 Dec 2026): it is only for Rex and his loved ones; never suggest selling or publishing it.
- **Lucky Ludo** (branch `ludo`): ads are fine in the Google Play version, never betting or real-money play (16 Dec 2026).
- **Game assets** (19 Dec 2026): Rex asks for his game's assets one at a time: build and save each; when he says to hand them over to Codex, give Codex all of them. Where they're saved and the plan agreed with Codex: `game/README.md` in the bridge repo.
- **Banking apps must keep working** (13 Dec 2026): no Shizuku, no Wireless/USB debugging on Rex's phones unless he decides it knowing banks may refuse to run. Never uninstall XARVIS; to undo work, release the old code as a new version.

## How a change ships

1. Work on `main` (test-direct is retired: pushing it built a second time for nothing), check locally (below), commit, `git push origin HEAD:main`. Commits that only touch CLAUDE.md, CODEX.md, AGENTS.md or docs/ don't build or release (paths-ignore).
2. Wait for "Build XARVIS APK" on main (~4 min), then "Make update patches" (~5 min; `patches.json` appears last in the release).
3. Update the phones: S22 → the G-Tab's XARVIS chat "update my S22" (quiet) or the live line on the S22's XARVIS Updater; G-Tab → live line: `open XARVIS Updater` / `try tap Update all` / `if Update — download: tap Update — download`. XARVIS restarts itself; `status/<build>.md` in the bridge repo shows the new version.
- Use the REST API (`gh api …`); GraphQL (`gh run watch`, `gh release list`) is blocked here. CI errors: `gh api repos/rexraja89-oss/XARVISS/check-runs/<job>/annotations`.
- `./gradlew` needs an Android SDK (none here) — rely on CI.

## Local checks (fast, before pushing)

A plain Kotlin/JVM Gradle project in the scratchpad (`gradle -q test`, kotlin("jvm") 2.0.21, junit 4.13.2, org.json, kotlinx-coroutines) compiling copies of pure files + their tests, e.g. mission/{Mission,MissionRunner,LiveLine}.kt + agent/PhoneAgent.kt + a stub of task/SkillMatch; hands/VideoPacer. Recreate it if the scratchpad was wiped.

## Reaching the phones

- **Live line** (fastest, ~1.5–2.5 s a round): `python3 tools/live.py do tab|s22 [--no-shots] "step" "step"` in the bridge repo clone; `serve &` keeps the line open. Ably road (keys in `live/<build>.json`, never print them). Details: `docs/notes/16-live-line.md`.
- **Missions** (GitHub files, slower): `missions/<id>.txt` → `reports/<id>/report.md`. Language and rules: `docs/notes/14-missions.md`.
- A locked phone answers "locked" — ask Rex to unlock; Android's install prompts and the reCAPTCHA need his tap.
- **Codex (OpenAI) has its own bridge** (Rex, 18 Dec 2026: "So I can choose any of you anytime"): its own key and private repo `xarvis-codex`, its own switch (☰ → 📱 My devices → 🛠 Claude's missions → "Let Codex use this phone"); XARVIS's locked rules hold on its line too (off for one day; Rex put them back 19 Dec 2026: "put it back"), and Rex's rules for it are in `CODEX.md`. Its code comes as `codex/` pull requests that go out by themselves after CI. Don't use its key; it doesn't use ours. Details: `docs/notes/16-live-line.md`.

## Phones (Dec 2026)

- **Galaxy S22 Ultra** — main phone, `full` build (Hands/Eyes built in), Android 13, Gemma on the phone.
- **G-Tab Model S** — second phone, `benco` build (the flavor name stayed), Android 16, no camera/GPS, separate XARVIS Hands app. Replaced the benco V91s Plus (died, water; unlinked from the S22).
- Both have XARVIS, XARVIS Remote, XARVIS Updater; linked to each other; Gemini keys shared over the link.

## Index — read the file for the topic you touch

| File | What's in it |
|---|---|
| `docs/notes/01-development-and-updater.md` | CI, releases, XARVIS Updater (patches, fingerprints, silent update-all, "update my S22") |
| `docs/notes/02-signing.md` | Version numbers and the permanent signing key |
| `docs/notes/03-ai-model.md` | Gemma model file, Fast/Smart brain switch |
| `docs/notes/04-hands.md` | XARVIS Hands (Accessibility; separate app vs built-in) |
| `docs/notes/05-eyes-remote-relay-tasks.md` | **Big one:** Eyes & faces, remote control (viewer, live video, touch, pattern drawing, LockPad, compact layout), files/clipboard, PhoneAgent, Job Hunter, relay (EMQX), XARVIS Direct, XARVIS Remote app, XARVIS Helper, Task mode, skills & Night Shift, Guard mode — search it by name |
| `docs/notes/06-situation.md` | Status cards between phones, alerts, "status report" |
| `docs/notes/07-wake-word.md` | "Xarvis" wake word, XARVIS Ears, mic rules |
| `docs/notes/08-shield.md` | Scam/link checks, security checkup |
| `docs/notes/09-watch-mode.md` | S22 as a silent room camera |
| `docs/notes/10-rescue.md` | Getting the S22 unstuck; **network check** recipe (slow internet, stuck uploads) |
| `docs/notes/11-restart-direct-boot.md` | Restart from afar, XARVIS Remote before first unlock |
| `docs/notes/12-sentinel-face.md`, `13-sentinel-door.md` | Sentinel welcome animation; face check at the door |
| `docs/notes/14-missions.md` | Claude's missions (language, runner, bridge repo) |
| `docs/notes/15-android-14.md` | Prepared for the S22's Android 14+ update (`test-a14`) |
| `docs/notes/16-live-line.md` | Live line (relay/ntfy/Ably), speed work, key handovers, unlink, quiet missions |
| `docs/notes/17-g-tab.md` | The G-Tab replacing the benco |
| `docs/notes/18-lucky-ludo.md` | Lucky Ludo game (branch `ludo`, home-screen app) |
| `docs/notes/19-fill-form.md` | "Fill this form" |
| `docs/notes/20-xarvis-code.md` | XARVIS Code (on-phone coding agent) |
| `docs/notes/21-briefing.md`, `22-reminders.md`, `23-emotion-emergency.md` | Briefing, reminders/nudges, emotion & emergency calls |
| `docs/notes/24-devices-old.md` | Old device notes (benco era) |
| `docs/notes/25-how-xarvis-answers.md` | Brain, tools, chats, memory, web reading |
| `docs/notes/26-photos-linking.md` | Photos and linking phones |
| `docs/notes/27-lessons-learned.md` | **Things learned the hard way** — skim before risky changes (installs, permissions) |
| `docs/notes/28-architecture.md`, `29-cloud-brain.md`, `30-roadmap.md` | Architecture, cloud brain chain, Rex's roadmap / bucket list |
| `docs/notes/31-call-keeper.md` | Call Keeper (**undone 13 Dec 2026** at Rex's request — code back to 10 Dec; a record only) |
| `docs/notes/32-google-play.md` | Google Play developer account (Rex Imagination Studio), Lucky Ludo with ads, new projects |
| `docs/notes/33-on-its-own.md` | **XARVIS without Claude** (25 Dec 2026): swappable brains, learned jobs and skills, stronger agent, self-repair |
