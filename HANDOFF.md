# Handoff: resuming this later

Read this first if you're picking this repo back up in a new session. It says what's done, what's verified,
what's still open, and one thing to be careful not to repeat.

## Where things stand

- **Location:** `/home/hugues/projects/spring-multipart-split-repro`, a standalone git repo, one commit (`a515abb`
  on `main`), nothing pushed anywhere, nothing posted anywhere.
- **The bug is reproduced and the fix is verified**, freshly, from a clean checkout:
  - `./mvnw clean test` → 33 of 48 tests fail against stock `spring-web` 7.1.0.
  - `./mvnw clean test -Ppatched` → all 48 pass with the candidate fix in `src/patched/...` shadowing it.
  - Also checked (see README "Which versions are affected"): 7.0.10 (same bug), `main` as of 2026-12-05 at
    commit `ced04653` (same bug, unfixed), and commit `b6fdd4317e...` which touched the same method for an
    unrelated boundary-detection fix without touching this.
- **Read `README.md` in full** before doing anything else with this — it has the bug explanation, the fix
  rationale, the version survey, a security-impact assessment, and a step-by-step upstream-contribution plan.
  `ISSUE.md` is a draft report with placeholders (`[sha]`, `[link]`, etc.), not ready to post as-is.

## What is NOT done yet

- **Nothing has been filed, posted, or submitted anywhere.** No GitHub issue, no PR, no public link to this
  repo. That is a deliberate stop: the README's step 1 says to search again for an existing report close to
  submission time, and step 2 says to read `spring-framework`'s current `CONTRIBUTING.md` before doing anything
  else — both need to happen right before filing, not from this handoff note.
- The tests in `src/test/java/repro` use this repo's own `Fixtures` helper, not `spring-web`'s own test style.
  README step 4 says to port the relevant scenarios into `spring-web`'s own test files before opening a PR —
  not done.
- The fix has not been re-diffed against whatever `spring-web` branch a PR would actually target (it's diffed
  against 7.1.0 release source, see `patch/multipart-parser.diff`); the branch may have moved.
- No reporter identity or public hosting decision has been made for this repo. Don't push it anywhere or use
  anyone's name/email on an issue or PR without asking first.

## One thing to be careful not to repeat

Earlier in the session that produced this, I (the assistant) stated there was a known upstream issue
`spring-framework#37758` matching this bug, based on a web search summary. That turned out to be unverifiable —
GitHub returns `410 Gone` for that issue number, and a direct search of the issue tracker found nothing matching
this failure mode. The README and ISSUE.md are written to flag this as unverified rather than repeat it. If a
future session (or you) finds what looks like a matching upstream issue, open the actual issue page and read it
before citing it as confirmed — don't take a search result's summary at face value here, since it was wrong
once already on this exact topic.

## Resuming the contribution work

1. Read `README.md`'s "Contributing this upstream" section — it's the plan, in order.
2. Search again for an existing report (commands are in that section).
3. Fill in `ISSUE.md`'s placeholders once there's a decision on hosting this repo publicly and on reporter
   identity.
4. If asked to continue implementation (porting tests into `spring-web`'s own style, re-diffing the fix, etc.),
   that's new work a session can do directly in a clone of `spring-framework` — this repo doesn't need to grow
   much further once the issue/PR plan is executed.

## Also open from the original tunelad session (unrelated to this repo)

This repo was spun out of a separate project, `tunelad`, while investigating a flaky integration test there
(`TuneTracksIT`) that turned out to be this Spring bug, not a tunelad bug. Back in `tunelad`
(`/home/hugues/projects/tunelad`), on branch `test/tune-tracks-it-flake` (nothing committed there yet), two
unrelated flaky-test threads are still open and were not addressed:
- `TuneTracksIT` itself: now explained by this bug, but tunelad has no fix of its own yet (options discussed
  there: carry a local patched `MultipartParser` in tunelad's sources until Spring releases a fix, make only the
  test robust, or just document and wait — no decision was made).
- A `track-drawer` Playwright e2e test that flaked under load in full local test runs.
- A one-off `AccountApiIT` CI hang (seen once, not reproduced).
These are tunelad's concerns, not this repo's; mentioned here only so the connection isn't lost.
