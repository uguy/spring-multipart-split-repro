<!--
  Draft only. Read before posting:
  - Replace [sha] / [branch] / [version] placeholders.
  - Re-check for an existing issue close to submission time (see README.md, "Contributing this upstream").
  - Decide the reporter identity and whether to attach the standalone repository as a public link, before
    posting anything publicly. This file makes no claim about who files it or whether it has been filed.
-->

## Summary

`MultipartParser` (WebFlux's reactive multipart reader) throws `IndexOutOfBoundsException` (or, with a
Netty-backed `DataBuffer`, `IllegalArgumentException: maxCapacity : -1`) when a chunk boundary in the request
body happens to fall between the two bytes that follow a part delimiter — i.e. inside `CRLF` or inside `--`,
right after `CRLF--<boundary>`.

This is a question of how the network segments the body, not of its content: the same multipart body, sent the
same way, parses correctly or throws depending only on exactly where the transport splits it into buffers. A
client cannot reliably avoid triggering it, and an application cannot reliably avoid being exposed to it.

## Affected versions

Confirmed on **Spring Framework 7.1.0** and **7.0.10** (current releases on their lines at the time of writing),
and still present on **`main`** (checked against commit `[sha]`, [date]). See the linked repository for how
each was checked and for a third commit (`b6fdd4317e8086b02ecb8a5c7d62e5397d0ddda0`, "Fix boundary detection in
multipart parser") that touched the same method around the same time without addressing this.

## Steps to reproduce

Minimal standalone repro, tests and a candidate fix: **[link to the public repository, once it has one]**.

```bash
git clone [url]
cd spring-multipart-split-repro
./mvnw test   # 33 of 48 tests fail against stock spring-web
```

Or, without cloning anything, the shape of the smallest failing case:

1. A multipart body with boundary `XyZ` and two form fields, 123 bytes long in total.
2. Delivered to the server as exactly two buffers/chunks, split at byte offset 6 (right after the opening
   `--XyZ` and the first byte of its trailing `CRLF`).
3. The parser throws instead of returning the two fields.

The same body also fails when split at two other specific offsets (the suffix after each of its other two
delimiters), and the same shape of failure reproduces with every body tried (one field, an empty field, a binary
part), every `DataBufferFactory` tried (pooled Netty, unpooled Netty, the default heap one), through both the
package-private parser and the public `DefaultPartHttpMessageReader`, and through a real `reactor-netty`
`HttpServer` driven by a plain socket client using HTTP/1.1 chunked transfer encoding. Details and all of the
above as runnable JUnit tests are in the linked repository.

## Root cause

In both `MultipartParser.PreambleState.onNext` and `MultipartParser.BodyState.onNext`:

```java
int endIdx = this.boundary.match(buffer);
if (endIdx != -1) {
    DataBuffer boundaryBuffer = buffer.split(endIdx - 1);   // <-- throws when endIdx == 0
    ...
```

`this.boundary` matches the delimiter together with its two-byte suffix (`CRLF` or `--`, depending on which
`boundaryVariants` entry matched). `endIdx` is the index right after that match, within the *current* buffer.
The code assumes the match's two suffix bytes are both inside `buffer`, so splitting at `endIdx - 1` always
leaves at least the suffix's second byte behind. That is false exactly when the suffix's first byte was the
*last* byte of the *previous* buffer (already consumed and released by the previous call): then `endIdx` is `0`
and `buffer.split(-1)` is requested.

## Suggested fix

Detect `endIdx - 1 < buffer.readPosition()` (the split point falls before this buffer's own content) and, in
that case, split at `buffer.readPosition()` instead (an effectively empty split) and prepend the one suffix byte
that logically belongs to `buffer` but was consumed as part of the previous buffer's match — it can be
reconstructed because the suffix is always either `CRLF` or `--`, and `buffer`'s own first byte is already the
suffix's second byte. A full patch and the tests that pass with it applied (and fail without it) are in the
linked repository, at `patch/multipart-parser.diff`.

I'm not confident this is the minimal fix — an alternative would adjust the matcher so `endIdx` is never
reported in a position the following `split` can't act on, avoiding the extra allocation this fix introduces —
but it is correct, contained to the two affected methods, and covered by tests, so I'm offering it as a starting
point rather than withholding a report until I'm sure it's the "right" shape.

## Impact

This is a correctness/availability issue (requests fail with a 500 that should succeed, under conditions outside
the application's control) and, on stock Spring, also leaves the buffers involved in a failing split
un-released on the error path — worth knowing about for anyone running with a pooled, off-heap buffer allocator
(Reactor Netty's default), though I want to be clear that I have not demonstrated this causing an actual
availability failure of a server, only that affected requests' buffers are not released through the normal path.
I don't believe it rises to something that needs private disclosure (no data exposure, no memory-corruption, no
demonstrated single-request denial of service), but I'm flagging the buffer-retention angle explicitly in case a
maintainer reads it differently.
