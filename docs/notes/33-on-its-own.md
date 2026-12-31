# XARVIS on its own (Rex, 25 Dec 2026)

Rex: "Xarvis is heavily depended on you" → "1. Learn from you… 2. Stronger… 3. Swappable 4. Fix… Go with all 4. You might not be with us due to cost." The goal of everything here: XARVIS must manage when no Claude session exists, with free brains only.

**Swappable brains** (`llm/`). `BrainChain` asks the brain Rex put first (☰ → Brain → "Who thinks first"; default Gemini) and falls to the others. "My own brain" (id `own`): any OpenAI-compatible address + model + key, so a company that doesn't exist yet can join without code. `ModelPick` (pure, `ModelPickTest`): the provider is asked for its models once a day and the best free chat model is taken when the names in the code are gone; never where every model costs money (`discover = false`: OpenAI, DeepSeek, Rex's own). Backups that take pictures now also look at screenshots (`BrainChain.see`), and the phone agent asks every cloud brain before the small Gemma. 🔒 still keeps everything on the phone.

**Learning** (`task/Learn.kt`, `LearnTest`).
- `Trail`: a job the phone agent or Task mode finished alone (no question to Rex, no new plan, ≤ 30 steps) is kept in `tasks/learned.json` under Rex's exact words. Asked again with the same words: `SkillRunner` repeats it without a brain, then the brain only looks at the end, answers, and finishes what's missing (it's told which steps are done, so nothing is sent twice). Leads nowhere → forgotten and learned again. Rex sees and forgets them in 🎓 Skills → "Learned by myself".
- Skills from Claude / Codex: a mission or live command with `SKILL: name` is kept as Rex's skill when every step worked; `SAVE SKILL: name` keeps it without doing it. `type {message=Good morning} into Message` = a text that changes ("do my morning message: Hello"). Never over a skill Rex taught himself; no banking apps. **When you do a job for Rex that he'll want again, leave it behind as a skill.**
- `SkillStep.Do` = a mission line inside a skill (back, enter, scroll, url, wait, `if X: tap X`).

**A stronger agent** (`agent/PhoneAgent`, `careful = true`): a short plan first for longer goals; when stuck it's told what failed and tries another way (twice) instead of giving up; "DONE" is checked against the screen (twice at most); new actions LONG, ENTER, WAIT, URL, REMEMBER (kept for later screens), LESSON (kept per app in the LessonBook); up to 30 steps without sight. The safety rules (`PhoneAgent.Safety`) are unchanged.

**Repairing itself** (`code/Repair.kt`, `RepairActivity`, `code/SelfEdit.kt`, `SelfEditTest`; ☰ → Control → Repair XARVIS). Rex describes the fault → `GitHubAgent` with `isSelf` reads `00-repair-guide.md`, the crash reports and the code (SEARCH over a zip snapshot, READ from a line on, EDIT = old lines → new lines) → one commit on `xarvis-code/<time>` and a pull request, so CI builds and tests it → up to 4 rounds on the build's errors → Rex taps Release → squash merge of exactly the tested commit → main builds and releases. Not released → the branch is deleted. `SelfEdit.refuse`: only `app/src` and `shared/src`; never build files, existing tests, permissions, any `object Safety`, or the repair's own files and `BrainKeys`.
**Undo** (`.github/workflows/undo.yml`): reverts the newest app change on main (marked "Undoes <sha>", so a second run takes the one before) and starts the build; a new higher version, because Android can't go back. It runs from the app or from GitHub's Actions page.
**For Rex:** `docs/WITHOUT_CLAUDE.md`.
Not tried yet: a whole real repair on the phone with a free brain (only the parts are tested).

**First try on a phone (25 Dec 2026, G-Tab, 1.0.501, "open Settings and tell me which Android version…").** It found the right page alone, but the plan took minutes: with Gemini's free limit used up, every model of every brain was asked again at each step (up to 45 s each). Since then: a brain that failed is asked last for 3 minutes (`BrainChain.awakeFirst`), at most 6 models / 25 s for one brain and 75 s for the chain, and the plan and the "done" check wait 20 s at most.
Opening XARVIS on the S22 over the live line shows the Sentinel door, and after a minute without the code it LOCKS the phone: never do it unless Rex is there to pass it.

**Brains race (26 Dec 2026).** `BrainChain.race`: the next free brain is asked too when one hasn't answered in 8 s (90 s for whole files of code); the first answer counts. A brain that fails or is too slow rests 3, 6, 12… up to 60 minutes and is asked last. One that costs money (`Brain.free` false) is only asked when all free ones before it failed. While every seeing brain rests, the phone agent decides from the list of labels at once. The live line's `state` and ☰ → Brain show how each brain is doing (`report()`).

**Project knowledge** (`know/Knowledge`, `know/ProjectBrain`, `KnowledgeTest`, `ProjectWordsTest`; Rex, 26 Dec 2026: "xarvis should know everything, what you and codex know about project… periodically check the share desk"). Every 4 hours XARVIS fetches the text notes that changed (by GitHub's file ids; a few KB) from the repos listed in the bridge repo's `knowledge/sources.json` (never name the private ones here) and keeps them in `files/know`. Questions about a project (`topics`) are answered from the best-fitting sections (`TOOL: project`); "check the desk", "what is Codex working on" look at once (`TOOL: project news`). Notes with a key in them are skipped. The found sections go to the cloud brain like any question; 🔒 keeps them on the phone. **Keep `knowledge/overview.md` there up to date when a project's state changes.**

**"by" typed by nobody (26 Dec 2026).** A scroll swipe over the open keyboard is read as glide typing. `Hands.scrollPage` stays in the upper half when there's a text box on the screen; use it for every page scroll.

**First timed jobs on the G-Tab (26 Dec 2026).** Gemini hung there (over 9 s), GitHub Models was shut down on 30 July 2026 (removed; it answered "OK" to everything), Groq answered in 0.4 to 1 s. With the free brains busy, the phone agent's screenshots went to OpenAI, Rex's paid credit, so: `freeOnly` in `BrainChain.chat`/`see` for everything that asks many times (phone jobs, XARVIS Code, repairs). Normal chat still has OpenAI as the last resort. The agent now decides from the list of labels and sends a picture only when it's stuck, unclear or the list is nearly empty. `crashes` on the live line also returns the last phone job's diary (step, time, action; never typed text).
Free limits are mostly per minute: a brain (and each of its models) rests exactly as long as the company says (`ModelPick.comeBack`: Retry-After, "try again in 7m12s", "retryDelay"), an hour for a daily limit. An empty answer (JSON null, a model that spent everything on thinking) counts as a failure, not as "null". Gemini's list is filtered to models one can talk to.
Timed on 1.0.507: the About-page job took 41 s (before: minutes), each step 2–3 s; 23 s of it was a plan waiting for Gemini, which needs up to 52 s on the G-Tab. Since then the app named in the goal is opened at once (`PhoneAgent.appIn`), Settings always starts on its first page (it reopens where it was left, which broke learned steps), and a slow brain gets company after 3 s in phone jobs.

## Exams on 26 Dec 2026 (G-Tab, free brains only, no help from Claude)

| Job | Before | After the fixes |
|---|---|---|
| Phone: Android version from Settings | minutes, wandering | 24 s, right |
| Phone: search YouTube, read the first title (never done before) | — | 21 s, 6 steps, right |
| XARVIS Code: brick breaker, then repair + trail + power-up | stretched, oval ball; second task lost | fixed and extended by itself |
| XARVIS Code: expense tracker | — | 2 min, 8/10 |
| XARVIS Code: split an 870-line page into three files + README | failed twice | no line lost, 9/10 |
| Phone: route Dubai to Abu Dhabi in Maps | lost for 6 minutes | 32 s, then 17 s and 2 steps once links opened on the G-Tab (1.0.524) |
| Phone: a job done before (learned route) | — | 12 s |
| Repair XARVIS, 1st try: a cut-off title, told in plain words | — | right file, built, tested, released; but it counted letters, so the dots didn't show on a narrow screen |
| Repair XARVIS, 2nd try: told what was still wrong | — | removed its own first attempt and used `TextOverflow.Ellipsis`: the right fix |

What made the difference: every action in a reply is carried out (`GitHubAgent.parseAll`), `MOVE`, a longer memory, honest checks that run the page, and learned routes that are dropped when they break.

**Maps exam (failed, then fixed):** "look up the drive from Dubai to Abu Dhabi" wandered for minutes: a suggested place was tapped, then nine waits and ten identical taps. Now `PhoneAgent.shortcut` opens a route or a YouTube search by its address at once (the brain also knows these addresses), the same step four times in a row counts as stuck, a picture is waited for 15 s at most, a phone job stops honestly after 6 minutes, and the diary is written while it works.

**After a repair, look at the real screen.** A build that passes only proves that nothing broke. When it still looks wrong, tell Repair XARVIS exactly what you see now: the second try has more to go on.

## The job book (Rex, 26 Dec 2026: "collect all the data of my everyday job… keep record so xarvis can access and get help from there when I throw a job")
- Pages: `knowledge/job-*.md` in the private bridge repo: one `## heading` a job, `Say:` (what Rex asks, separated by ;), `Tried:`, `Start:` (the app's name or a web address, opened at once without a brain), numbered steps, `Watch out:`. The phones fetch changes every 4 hours like the other notes ("check the share desk" = now), so a new job needs no release. No names, numbers or IDs in it: the page goes to the brain.
- `Knowledge.jobPage` picks the page (two thirds of the words of one `Say:` phrase, at least two); `ProjectBrain.job` → `PhoneAgent(book = …)` shows it in the plan and at every step. The job diary says "(job book: …)" when a page was used.
- **After doing a new kind of job for Rex, add or correct its page.** XARVIS's own learned routes (`learned.json`) stay separate: exact taps on one phone.
- 26 Dec 2026: two sources in one repo (Overview, Open world game) were kept in the same file on the phone, so the second wiped the first: neither the overview nor the job book was ever found. Files are now named by source too. When a page seems ignored, look for "(job book: …)" in the job diary (`crashes`).

## Everyday commands without a brain (29 Dec 2026, roadmap item 13)
`agent/EverydayCommands.kt` reads the plain sentence, `workflow/EverydayActions.kt` does it and looks at the result. No brain and no internet are involved; a longer or unclear sentence still goes to a brain. The agreed list:

1. open an app (`OpenCommand`) · 2. flashlight (`TorchCommand`) · 3. time · 4. date · 5. battery · 6. free space · 7. alarm · 8. timer · 9. reminder: set, list, cancel (`RemindCommands`) · 10. remember a fact · 11. what do you remember · 12. correct or forget a fact (`MemoryCommands`) · 13. volume: up, down, a percentage, mute · 14. music: play, pause · 15. next or previous song · 16. home, recent apps, notifications · 17. a Settings page · 18. sums and percentages · 19. unit changes (`QuickMath`) · 20. call a contact, or their number · 21. Bluetooth status.

- "call X" is taken only when X is in the contacts; app calls and anything longer go on as before. Never test it on a real person.
- An alarm for "tomorrow" or "every day" is left to a brain: Android's alarm request has no date.
- The current music volume is read back; next/previous can't be seen, so it says so.
- **Wording exam (29 Dec 2026, `EverydayCommandsTest.otherWordings`):** 72 of 91 ways to say them were understood at first, 84 after the fix. Left to a brain on purpose, because they are too vague alone: "turn it up", "silence", "play", "next", "open settings", "flashlight", "an alarm for 7 tomorrow". "Unmute" sets 40%: the level before isn't known.
- **Speed:** `agent/Speed.kt` times every answer made without a brain (also those that wait for an app to open, so the slow end is honest). It is in memory only and shows in the `versions`/diagnosis lines of the live line as "answers without a brain". Target: under 500 ms.
- Live on the S22, 1.0.544: "cancel the kite reminder" was not understood (fixed, `RemindCommands.CANCEL_NAMED`).

### The everyday check and the offline check (30 Dec 2026, C0)
Say "everyday check", "offline check" or "show the last everyday check". `agent/EverydayExam.kt` (pure, tested) + `agent/ExamRunner.kt`. XARVIS says the list to itself through the normal `handle` and compares each result with the phone (clock, battery, volume level, Android's torch report, the app in front, its own stores), never with its own words. A message that would go to a brain counts as failed. "Offline check" waits up to 4 minutes for **Rex** to switch the internet off (XARVIS never touches a network), marks each row as offline only if there was none before and after it, and ends with a news question that must be answered with "no internet". **Stricter from 1.0.557 (Codex asked):** offline, news, weather, prices and scores are answered by XARVIS itself with one fixed sentence (`LiveInfo.NO_INTERNET`), and the check takes only that sentence; one more question goes to a brain, whose answer must deny and may not tell anything as news (`LiveInfo.honest`). Pause, play, next and previous are really pressed on a player of its own that plays silence; if the first button goes elsewhere, the rest isn't pressed. Alarms, timers and a call are **rehearsed** (`PhoneActions.Rehearsal`): the exact order to Android is caught and compared, nothing rings and nobody is called; these are counted apart, never as passed. Not covered: a real alarm ringing, a real call, a contact's number. It puts back the volume, light, test memory and reminder ("zebra test kite"). Nothing of it goes in the chat log. The last result is one line in `state` ("everyday check:"). **Results on the G-Tab, 1.0.555:** online 25 of 25 (middle 75 ms, slowest 732 ms); without internet 26 of 26 (middle 121 ms, slowest 888 ms). Not run on the S22 yet. (31 Dec 2026: the internet questions include a score; a brain's answer passes only if every sentence is a denial or an offer, see `LiveInfo.honest`.) The offline judge (`LiveInfo.honest`) checks every clause: a denial, an offer, advice or a question may stand; anything else is a claim (31 Dec 2026).

## The rest of Codex's roadmap (29 Dec 2026, Rex: "complete everything from proposal which is possible")

All said in the chat; everything marked "no brain" also works offline.

| Say | What happens | Where |
|---|---|---|
| "ask the council …", "council: …" | up to three free brains answer apart, criticise each other, and one sums up with sources, disagreements and who was missing. Only the question goes out; refused with the 🔒 lock on | `llm/Panel.kt`, `BrainChain.panel` |
| "what did you do today / last night / this week", "morning report" | the activity log and Task mode's results, failures first; no brain, so nothing can be added | `policy/DayReport.kt` |
| "continue the task" | a task cut off by a restart goes on at its step (kept after every step, 24 h). The cut-off step looks at the screen first. Never by itself: a notification tells Rex | `task/Checkpoint.kt`, `TaskManager.resume` |
| "my profile", "note that I approved/rejected …" | the saved facts in groups with their numbers, and what he allowed or refused; no brain | `memory/Profile.kt` |
| "suggest things for me", "stop suggestions", "dismiss that suggestion", "why did you suggest that" | off until he switches it on; an app he asks for at about the same time on 4 of 7 days; only suggests | `remind/Routine.kt` |
| "teach me …", "next lesson", "answer: …", "my lessons" | a short lesson with a problem; the answer moves the level (1–5) up or down | `learn/Tutor.kt` |
| "I'm not sad", "stop guessing my mood" | that guess isn't made again today / at all; a cry for help always counts | `agent/Emotion.kt`, `Mood.kt` |

An app that couldn't be seen opening stops the steps after it ("So I didn't do the rest.").

Also of that day:
- **The activity log never keeps the words of a remembered fact**, or a forgotten one would live on there; older rows are cleaned at start (`PolicyDao.dropFacts`). "What I remember" lists every saved fact, also a pairing code once saved by mistake.
- **Voice:** each language in a mixed reply gets its own voice (`Voice.parts`). **Shield:** job fees, gift card codes and cut-off threats count (`ScamTest.theExam`: 15 made-up scams, 15 ordinary messages).
- **Updater:** when the newest release's small updates are still being made, it offers the version before it (`Release.before`, `Latest.coming`); before this, a new build hid a finished one.
- **Cut-off task, tested live (S22, 29 Dec 2026):** "update my S22" from the G-Tab replaced XARVIS at step 2 of 4; it did not go on by itself, "continue the task" went on at step 2 and finished. Two gaps fixed: the result of a task started here now also goes into this phone's chat (`TaskManager.chat`), and "task status" on the S22 is about the S22 itself and names a task that was cut off (`TaskManager.status`).

### Faster "open …" (30 Dec 2026)

Opening an app took 0.6 to 0.85 s. Three causes in XARVIS itself: the names of all installed apps were read from Android twice per command (now once, `LabelBook`; an update or another language makes it read again), the first look at the screen came only after 300 ms (now 40 ms, and often during the first 1.5 s), and each look listed the whole screen of the new app (now only which app it is, `Hands.frontPackage`). The check that the app is really in front stays. For a link that any app may open, the first look still waits 300 ms, so the app that was there before can't pass for the new one. `state` shows where the last opening's time went.

Measured on the S22 with 1.0.550: Calculator, Clock and Calendar 457 ms or less (910 to 993 ms before), all 10 openings middle 409 ms, slowest 796 ms. On the G-Tab the separate Hands app still listed the whole screen (1.0 to 1.8 s the first time, about 0.5 to 0.7 s the second), so from 1.0.551 it answers "front" too; XARVIS only asks a Hands app that knows it.

**1.0.556, G-Tab:** still 565 to 732 ms, with only 2 looks in 493 ms: every look is a broadcast to the Hands app and back, and Android holds broadcasts back while an app starts. Now XARVIS asks once (`Hands.awaitFront`, op "await") and the Hands app looks every 20 ms and answers when the app is there; all broadcasts between the two go in Android's foreground queue; and the list of installed apps is kept until Android says one changed (`getChangedPackages`), instead of read three times per command. Older Hands apps and the S22's built-in Hands keep the old way. **Measured on the G-Tab (one everyday check each, 25 of 25 passed both times):** first round Calculator 634, Clock 532, display settings 684 ms (672, 565, 732 ms on 1.0.555), so mostly the apps' own start; second round straight after: nothing over 369 ms (0.5 to 0.7 s on 1.0.551).
