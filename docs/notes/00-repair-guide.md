# XARVIS repair guide (read by XARVIS itself before it changes its own code)

XARVIS is one Android app in Kotlin. App code: `app/src/main/java/com/xarvis/ai/`. Code shared with the small apps: `shared/src/main/java/com/xarvis/ai/`. Built twice: `full` (S22: Hands and Eyes built in, `app/src/full`) and `benco` (G-Tab: separate Hands app, `app/src/benco`).

Where things are (under `com/xarvis/ai/`):
- `XarvisCore.kt` the heart: starts everything, state, requests from the linked phone
- `agent/XarvisAgent.kt` decides what a message means and answers; `agent/PhoneAgent.kt` uses a phone step by step; `agent/PhoneTargets.kt` this phone or the linked one
- `task/` Task mode, skills, learned jobs, night shift; `mission/` Claude's and Codex's lines and missions
- `llm/` brains: `BrainChain` (order, backups), `CloudLlm` (Gemini), `OpenAiCompat` (the others), `LocalLlm` (Gemma)
- `hands/` tapping and seeing the screen, remote control; `net/` in `shared` the link between the phones
- `voice/`, `ears/` speaking and listening; `eyes/`, `faces/` camera; `guard/`, `watch/`, `sentinel/`, `shield/` protection
- `jobs/` Job Hunter; `brief/`, `remind/` briefing and reminders; `files/`, `tools/` files, web search
- `ui/` screens (`ChatParts.kt` the ☰ menu, `XarvisScreen.kt` the chat); `code/` XARVIS Code and self-repair
- `docs/notes/` the story of every part, by topic

How to fix something:
1. A crash report names the file and line of the fault: the first line that starts with `at com.xarvis.ai`. READ that place first.
2. No crash report: SEARCH for words Rex saw on the screen, then READ around them.
3. Change as little as possible with EDIT. Never rewrite a whole file. Keep the names other files use.
4. Common causes: something is null that wasn't expected; a list is empty; screen work off the main thread or network work on it; Android refusing something (wrap it in `runCatching`); a web service that changed its address or its answer.
5. The build runs all tests. When a test fails, the change is wrong, not the test.

Never change: the safety rules (`object Safety`, banking apps, passwords, codes), permissions in the manifest (Android may then refuse to install the update), the build files, existing tests.
