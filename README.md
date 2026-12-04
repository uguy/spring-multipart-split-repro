# Spring WebFlux multipart parser: a split inside a delimiter's suffix throws

A standalone, reproducible bug report, test suite and candidate fix for a bug in
`org.springframework.http.codec.multipart.MultipartParser` (module `spring-web`), affecting the reactive
(WebFlux) multipart reader used by `@RequestPart`, `ServerRequest.multipartData()`, and anything else built on
`DefaultPartHttpMessageReader` / `MultipartParser`.

**This repository is unrelated to any other project.** It exists only to make the bug, its fix and its evidence
independently checkable, as a basis for an upstream report.

## The bug, in one sentence

When the network delivers a multipart request body in more than one chunk, and a chunk boundary happens to fall
between the two bytes that follow a part delimiter (`CRLF--boundary` is followed by either `CRLF` or `--`), the
parser throws `IndexOutOfBoundsException` (or, with a Netty-backed buffer, `IllegalArgumentException: maxCapacity
: -1`) instead of parsing the body.

Because the cut position is a question of network timing, not of the request's content, **a client cannot avoid
it, and the server cannot predict it**: the same bytes, sent the same way, succeed or fail depending on how TCP
happened to segment them, or on exactly where `Transfer-Encoding: chunked` chunk boundaries land.

## Where exactly

`MultipartParser` has two methods with the same bug, in `PreambleState.onNext` and `BodyState.onNext`:

```java
int endIdx = this.boundary.match(buffer);
if (endIdx != -1) {
    DataBuffer boundaryBuffer = buffer.split(endIdx - 1);   // <-- here
    ...
```

`this.boundary` matches the delimiter **plus its two-byte suffix** (`CRLF` after an opening delimiter, or `--`
after the closing one — see `boundaryVariants`). `endIdx` is the index right after the full match. The code
assumes the whole suffix is in `buffer`, so splitting at `endIdx - 1` always leaves at least the suffix's last
byte in `buffer`.

That assumption fails when the match's last byte is `buffer`'s very first readable byte: then the suffix's
*first* byte was the *last* byte of the *previous* buffer, which the previous call to `onNext` has already
`split` off and released. `endIdx - 1` is then `buffer.readPosition() - 1`, i.e. **before** the buffer's first
readable byte, and `split` is asked for a negative length.

## Reproducing it

Requirements: JDK 21+, a network connection the first time (to resolve the `build-helper-maven-plugin`'s own
dependencies and, optionally, an older `spring-framework.version` for the version survey below). No other setup.

```bash
./mvnw test                     # against the real, unpatched spring-web: fails
./mvnw test -Ppatched            # the same tests, with the candidate fix shadowing spring-web's class: passes
```

### What the tests show

| Test class | What it checks |
|---|---|
| `SplitPositionsTest` | Cuts a small multipart body (several shapes: two fields, one field, an empty field, a binary part whose bytes imitate delimiters) into exactly two buffers, at **every** possible position, over three `DataBufferFactory` implementations (pooled Netty, unpooled Netty, the plain heap one). Expects the parts that were sent. Also documents that only the handful of cuts landing inside a delimiter's two-byte suffix are the ones that fail. |
| `AllChunkingsTest` | The same bodies delivered one byte per buffer (the worst case for any streaming parser), and every possible **three**-buffer cut (to show the bug is not an artefact of exactly two buffers). |
| `BufferReleaseTest` | When the parse throws, are the buffers it was handed released? With stock Spring, no: this is why the bug is also a resource-retention issue, not only a functional one (see "Security impact" below). |
| `ServerEndToEndTest` | The same bug through a **real** `reactor-netty` `HttpServer` and `RouterFunctions`, driven by a plain TCP client that sends the body as HTTP/1.1 chunked chunks with a short pause between them — so the chunking is simple, explicit, and not a trick of the test harness. Includes a direct-memory-growth measurement across many failing requests versus the same number of succeeding ones. |

Run `./mvnw test -Dtest=SplitPositionsTest` against an unpatched build and read the failure messages: each one
names the exact byte offset(s) that break, for each body shape and buffer type.

### Which versions are affected

Two independent ways to check a version, both reproducible from this repository:

**A. Against a released artifact**, by overriding the dependency version (declared as an override point in
`pom.xml`'s `<properties>`):

```bash
./mvnw test -Dspring-framework.version=7.0.10 -Dtest='SplitPositionsTest#a_body_cut_in_two*'   # fails the same way
./mvnw test -Dspring-framework.version=7.0.0  -Dtest='SplitPositionsTest#a_body_cut_in_two*'   # fails differently (older bug)
```

**B. Against an arbitrary commit's source**, including unreleased branches, by fetching that commit's
`MultipartParser.java` straight from GitHub into `src/patched/java/...` (the same path the fix normally lives
at) and running the `patched` profile, which shadows `spring-web`'s own class on the test classpath with
whatever is in that file — fix or not:

```bash
curl -s "https://raw.githubusercontent.com/spring-projects/spring-framework/<sha-or-branch>/spring-web/src/main/java/org/springframework/http/codec/multipart/MultipartParser.java"   -o src/patched/java/org/springframework/http/codec/multipart/MultipartParser.java
./mvnw test -Ppatched -Dtest='SplitPositionsTest#a_body_cut_in_two*'
# restore the fix afterwards: git checkout -- src/patched/java/.../MultipartParser.java
```

At the time this was written (checked with method A for released versions, method B for `main` and the one
pre-release commit named below):

- **7.1.0** and **7.0.10** (the current releases on their respective lines): confirmed.
- **`main`** (unreleased, checked against the live GitHub source on 2026-12-05, commit `ced04653`): still has
  the unguarded `buffer.split(endIdx - 1)` in both `PreambleState` and `BodyState`, so the bug is still present
  there.
- **Commit `b6fdd4317e8086b02ecb8a5c7d62e5397d0ddda0`** ("Fix boundary detection in multipart parser",
  2026-11-05): touched this exact code around the same time, for a different, already-fixed boundary-detection
  bug. Checked with method B: still fails the same 12 of 12 two-buffer-cut cases as 7.1.0 and `main`, confirming
  that commit did not address this failure mode.
- **7.0.0**: also throws, but with a different failure count/shape (3 of 12, not 12 of 12); it predates
  `boundaryVariants` (the CRLF/`--` suffix matching introduced later), so it is plausibly a related-but-distinct
  bug in the same area and was not chased further here. Mentioned for completeness, not as a claim that it is
  the same root cause.

Re-running method B before filing a report is worth doing again close to submission time, in case a fix has
landed on `main` since.

This was *not* checked against the Spring MVC (servlet) multipart reader, which is a different, non-reactive code
path; nothing here says anything about it.

## The candidate fix

`src/patched/java/org/springframework/http/codec/multipart/MultipartParser.java` is a full copy of the class
with a fix applied; `patch/multipart-parser.diff` is the diff against the unmodified 7.1.0 source (regenerate it
against whatever base version a PR will target).

The fix, at each of the two call sites:

1. Detect the situation: `endIdx - 1 < buffer.readPosition()`, i.e. the split point is before the buffer's own
   content.
2. In that case, split at `buffer.readPosition()` instead (an empty split, releasing nothing of substance) and
   pass the **whole** `buffer` on to `HeadersState`, after restoring the one suffix byte that is logically part
   of it but was already consumed as part of the previous buffer's match. Since the two-byte suffix is always
   either `CRLF` or `--`, its first byte is determined by its second, which `buffer`'s first byte already is —
   `withSuffixStart` writes it back without needing to touch the (already-released) previous buffer.

This keeps the state machine, the buffer lifecycle (one release per buffer that is actually released), and the
rest of `BodyState`/`PreambleState` unchanged. It is a two-method, one-helper change, not a parser rewrite —
on purpose, to keep the PR reviewable and the risk of regressions low.

**What I did not try to fix, and why:** there may be a more minimal fix that adjusts the *matcher* so `endIdx`
is never reported inside what the next `split` needs, avoiding the extra allocation in `withSuffixStart`
altogether. I did not pursue it because `DataBufferMatcher`/`CompositeMatcher` is shared with `HeadersState`'s
own header-boundary matching and changing its contract looked more invasive than the fix above, for a bug that
is otherwise fully contained in two methods. A Spring maintainer may well prefer that approach; this repository
provides the test suite either way (see "Reusing this for a different fix" below).

## Is this a security issue?

**Short answer: it is a low-severity availability concern (unauthenticated requests can be made to throw and,
until a 500 is answered, their buffer is held), not a data-integrity, confidentiality, or memory-corruption
issue.** Details, so the maintainers (and whoever triages a report) can judge for themselves rather than take my
word:

- **No corruption, no leaked data.** The exception is thrown deterministically when a buggy split is attempted;
  Netty's/the default implementation's range check catches it *before* any out-of-bounds read or write happens.
  Nothing is read past a buffer's bounds; no other request's or client's data is exposed. This is a crash-on-bad-
  input bug, not a memory-safety bug.
- **No crash of the server process.** The exception propagates through the parser's reactive chain and the
  request is failed with an HTTP 500 (confirmed by `ServerEndToEndTest`); the server keeps serving other
  requests. There is no process-wide denial of service from a single request.
- **A resource-retention problem that *is* worth flagging.** `BufferReleaseTest` and `ServerEndToEndTest` show
  that, on stock Spring, the two buffers involved in a failing split are **not released** on the error path (the
  exception happens inside the split itself, which runs before the method's normal
  `DataBufferUtils.release(...)` calls, so those never execute). For a pooled, off-heap allocator (the default
  with Reactor Netty) this is memory that stays allocated until GC finalization triggers Netty's leak-detector
  release path — which, in production (leak detection normally off or at `SIMPLE` level, not `PARANOID`), can be
  **never**, until the allocator itself reclaims it under pressure or not at all. `ServerEndToEndTest`'s direct-
  memory measurement is deliberately small-scale (tens of requests) and compares against a same-size control, to
  document the shape of the problem without constituting a usable attack script; this repository does not
  include, and will not include, a tool built to drive a server to resource exhaustion.
- **Trigger requires no authentication and no malformed input in the application sense** — a syntactically valid
  multipart body is enough, and whether the bug triggers depends on the attacker's control over chunking (which
  an attacker *can* exert deliberately, by choosing `Transfer-Encoding: chunked` chunk sizes or exploiting normal
  TCP segmentation of a large part) rather than on request content the server would otherwise reject. That is
  what moves this from "a flaky integration test" to "worth reporting through a path that gets eyes on the
  resource-retention angle," even though no single request or burst demonstrated here brings a server down.
- **Scope of what is affected:** any WebFlux endpoint that reads multipart bodies (`@RequestPart`,
  `ServerRequest.multipartData()`, Spring Cloud Gateway bodies that go through the same reader, etc.) on an
  affected Spring Framework version, when requests can arrive chunked in a way the application or its proxy does
  not control byte-for-byte (which is the common case — most reverse proxies and HTTP/1.1/2 stacks do not
  guarantee chunk boundaries align with any particular byte offset).

**What this means for the contribution path:** report it as a normal GitHub issue with the reproduction here, not
through Spring's private security disclosure process — the behaviour is a crash/retained-buffer bug triggerable
by ordinary traffic shapes, not an exploit that reads, corrupts, or exfiltrates data, nor one that reliably
brings a service down from a small number of requests. If, after reading the evidence above, the resource-
retention angle looks more serious to a maintainer than it does here (for instance if they know of a traffic
pattern that amplifies it further), they are better placed to decide whether to route it through
`security@spring.io` instead; this repository's evidence supports either path without needing to be rewritten
for it.

## Contributing this upstream: suggested steps

1. **Search again, close to submission time**, for an existing report. The two issue numbers and one PR I found
   in preliminary searching (described below) **did not have a resolvable issue** when checked (GitHub returned
   `410 Gone` for one numbered issue, and the project's search API found no open issue matching this failure
   mode) — treat every claim about "an existing upstream issue" as unverified until you load the issue's page
   yourself, since this is the kind of claim that is easy to get wrong from a search summary alone. Re-run:
   ```bash
   # requires `gh auth login` once
   gh issue list -R spring-projects/spring-framework --search "MultipartParser split boundary buffer"
   gh issue list -R spring-projects/spring-framework --search "multipart IndexOutOfBoundsException"
   ```
2. **Read `spring-framework`'s `CONTRIBUTING.md`** at the version you're targeting (it changes over time) for
   the current expectations: issue first vs. PR first, DCO sign-off (`git commit -s`), branch naming, and which
   branch to base a fix on (usually the oldest still-supported line that has the bug — check `7.0.x` vs `main` /
   `7.1.x`'s current state, since a fix typically needs to be backported or based on the oldest affected
   maintenance branch per their policy).
3. **File the issue first**, using `ISSUE.md` in this repository as a draft starting point — it is written to
   stand on its own, with the reproduction steps inlined, so a maintainer does not need to clone this repository
   to understand the bug. Attach or link this repository once it has a public home (the maintainers may ask for
   the test added directly to `spring-web`'s own test suite instead, which is normal and fine — see next step).
4. **Before opening a PR**, port the relevant tests into `spring-web`'s own test file,
   `MultipartParserTests`/`DefaultPartHttpMessageReaderTests` (check both; the second is closer to this
   repository's approach of going through the public reader rather than the package-private parser), using
   their existing helpers and buffer factories (`DataBufferTestUtils`, parameterized over
   `AbstractLeakCheckingTests` where applicable) rather than this repository's bespoke `Fixtures` class. Keep the
   *scenarios* (every two-buffer cut; the specific "cut inside the suffix" case named explicitly, since that is
   the regression test that actually matters long-term) but adapt them to the project's own test style and
   copyright header.
5. **Apply the fix** from `patch/multipart-parser.diff` (or a cleaner equivalent — see "What I did not try to
   fix" above) to the actual `spring-web` source, re-diffed against the branch you're targeting, since this
   repository's base version may have drifted from it by the time you submit.
6. **Run spring-web's full test module**, not just the new tests, before opening the PR — a change to shared
   state-machine code this central deserves it.
7. **Write the PR description to lead with the one-sentence bug summary and the minimal repro** (a byte offset
   and buffer count is enough for a maintainer to follow without running anything), then the fix rationale, then
   the test list. Link the issue. Do not restate the whole of this README; point to it only as supporting
   evidence if asked.
8. **Expect feedback on the approach**, in particular on whether `withSuffixStart`'s extra allocation is
   acceptable or whether they'd rather adjust the matcher (see above) — this is exactly the kind of judgment call
   maintainers of a hot-path parser like to make themselves, so arriving with a working, well-tested fix *and*
   stated alternative is more useful than arriving certain of the one true solution.

## Repository layout

```
pom.xml                                     Minimal Boot 4.2 / Framework 7.1 WebFlux project; "patched" profile
patch/multipart-parser.diff                 The candidate fix, as a diff against stock spring-web 7.1.0
src/patched/java/.../MultipartParser.java   The same class, fixed; shadows spring-web's own on the test classpath
src/test/java/repro/Fixtures.java           Shared multipart-body builders, chunking helpers, and a parse() that
                                             only uses Spring's public API (DefaultPartHttpMessageReader)
src/test/java/repro/SplitPositionsTest.java Exhaustive two-buffer-cut tests, several body shapes and buffer types
src/test/java/repro/AllChunkingsTest.java   One-byte-at-a-time and three-buffer-cut tests
src/test/java/repro/BufferReleaseTest.java  Confirms buffers are (or, on stock Spring, are not) released on error
src/test/java/repro/ServerEndToEndTest.java Same bug through a real reactor-netty HttpServer and a raw TCP client
ISSUE.md                                    Draft issue text, ready to paste into GitHub (review before posting)
```

## Reusing this for a different fix

If a maintainer or another contributor wants to try a different approach (e.g. adjusting the matcher instead of
patching the two call sites), the test suite does not assume *how* the fix works — only that parsing succeeds and
buffers are released. Swap the file under `src/patched/java/...` for a different candidate and re-run
`./mvnw test -Ppatched`.
