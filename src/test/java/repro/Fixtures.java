package repro;

import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ReactiveHttpInputMessage;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.FormFieldPart;
import org.springframework.http.codec.multipart.Part;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import reactor.core.publisher.Flux;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Multipart bodies, ways to chop them into buffers, and a parse helper that uses only Spring's public API. */
final class Fixtures {

    static final String BOUNDARY = "XyZ";

    static final MediaType CONTENT_TYPE = MediaType.parseMediaType("multipart/form-data;boundary=" + BOUNDARY);

    /** A multipart body and what a correct parser must find in it, as "name|filename|hex content" lines. */
    record Body(String label, byte[] bytes, List<String> expected) {
        @Override
        public String toString() {
            return label;
        }
    }

    /** A DataBuffer factory under test; the bug is in the parser, so it must show whatever the buffer implementation. */
    record Factory(String label, Supplier<DataBufferFactory> supplier) {
        @Override
        public String toString() {
            return label;
        }
    }

    static Stream<Factory> factories() {
        return Stream.of(
                new Factory("netty-pooled", () -> new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT)),
                new Factory("netty-unpooled", () -> new NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT)),
                new Factory("default-heap", DefaultDataBufferFactory::new));
    }

    static Stream<Body> bodies() {
        return Stream.of(
                body("two text fields",
                        text("a", "value"), text("b", "other")),
                body("one text field",
                        text("only", "x")),
                body("empty part body",
                        text("a", ""), text("b", "x")),
                body("file whose content looks like delimiters",
                        text("title", "hello"),
                        file("f", "a.bin", lookalikes())));
    }

    /** Two text fields, the second one {@code size} characters long. */
    static Body withLargeSecondField(int size) {
        return body("large second field", text("a", "x"), text("b", "b".repeat(size)));
    }

    /** Bytes that start like the delimiter ("CR LF - - X y Z") in many ways but never complete it with a suffix. */
    private static byte[] lookalikes() {
        return "\r\n--Xy\r\n-\r--XyZ-\n--\r\n\r\n--Xy".getBytes(StandardCharsets.ISO_8859_1);
    }

    private record Piece(String name, String filename, byte[] content) {
    }

    private static Piece text(String name, String value) {
        return new Piece(name, null, value.getBytes(StandardCharsets.UTF_8));
    }

    private static Piece file(String name, String filename, byte[] content) {
        return new Piece(name, filename, content);
    }

    private static Body body(String label, Piece... pieces) {
        var out = new ByteArrayOutputStream();
        var expected = new ArrayList<String>();
        for (Piece piece : pieces) {
            write(out, "--" + BOUNDARY + "\r\n");
            write(out, "Content-Disposition: form-data; name=\"" + piece.name() + "\""
                    + (piece.filename() == null ? "" : "; filename=\"" + piece.filename() + "\"") + "\r\n");
            if (piece.filename() != null) {
                write(out, "Content-Type: application/octet-stream\r\n");
            }
            write(out, "\r\n");
            out.writeBytes(piece.content());
            write(out, "\r\n");
            expected.add(describe(piece.name(), piece.filename(), piece.content()));
        }
        write(out, "--" + BOUNDARY + "--\r\n");
        return new Body(label, out.toByteArray(), expected);
    }

    private static void write(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String describe(String name, String filename, byte[] content) {
        return name + "|" + filename + "|" + HexFormat.of().formatHex(content);
    }

    // ---- chopping a body into buffers ---------------------------------------------------------------------

    static List<byte[]> cutAt(byte[] bytes, int... positions) {
        var chunks = new ArrayList<byte[]>();
        int from = 0;
        for (int position : positions) {
            chunks.add(java.util.Arrays.copyOfRange(bytes, from, position));
            from = position;
        }
        chunks.add(java.util.Arrays.copyOfRange(bytes, from, bytes.length));
        return chunks;
    }

    static List<byte[]> oneByteEach(byte[] bytes) {
        var chunks = new ArrayList<byte[]>();
        for (byte b : bytes) {
            chunks.add(new byte[] {b});
        }
        return chunks;
    }

    /**
     * Where a cut falls between the two bytes of the suffix ({@code CR|LF} or {@code -|-}) that follows a delimiter
     * ({@code CR LF - - boundary}; the first delimiter of the body has no leading CR LF): the situation of the bug.
     */
    static List<Integer> cutsInsideDelimiterSuffix(byte[] bytes) {
        var text = new String(bytes, StandardCharsets.ISO_8859_1);
        var cuts = new ArrayList<Integer>();
        for (String suffix : new String[] {"\r\n", "--"}) {
            int from = 0;
            String delimiter = "--" + BOUNDARY + suffix;
            while ((from = text.indexOf(delimiter, from)) != -1) {
                boolean opening = from == 0;
                boolean atLineStart = opening || text.startsWith("\r\n", from - 2);
                if (atLineStart) {
                    cuts.add(from + delimiter.length() - 1);
                }
                from += delimiter.length();
            }
        }
        return cuts.stream().distinct().sorted().toList();
    }

    // ---- parsing ---------------------------------------------------------------------------------------------

    /** Parses the chunks, delivered as separate buffers, like a server reading a request body would. */
    static List<String> parse(DataBufferFactory factory, List<byte[]> chunks) {
        return parseBuffers(Flux.fromIterable(chunks).map(chunk -> buffer(factory, chunk)));
    }

    static List<String> parseBuffers(Flux<DataBuffer> buffers) {
        var request = MockServerHttpRequest.post("/").contentType(CONTENT_TYPE).body(buffers);
        var reader = new DefaultPartHttpMessageReader();
        reader.setMaxInMemorySize(1024 * 1024);
        List<Part> parts = reader.read(ResolvableType.forClass(Part.class), (ReactiveHttpInputMessage) request, Map.of())
                .collectList().block();
        var found = new ArrayList<String>();
        for (Part part : parts) {
            if (part instanceof FormFieldPart field) {
                found.add(describe(part.name(), null, field.value().getBytes(StandardCharsets.UTF_8)));
            }
            else {
                byte[] content = DataBufferUtils.join(part.content()).map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                }).defaultIfEmpty(new byte[0]).block();
                found.add(describe(part.name(), ((FilePart) part).filename(), content));
                part.delete().block();
            }
        }
        return found;
    }

    static DataBuffer buffer(DataBufferFactory factory, byte[] bytes) {
        return factory.allocateBuffer(bytes.length).write(bytes);
    }

    /** What went wrong with one chunking: the exception, or the parts that differ from what was sent. */
    static String outcome(Body body, DataBufferFactory factory, List<byte[]> chunks) {
        try {
            var found = parse(factory, chunks);
            return found.equals(body.expected()) ? null : "parsed " + found + " instead of " + body.expected();
        }
        catch (RuntimeException e) {
            return e.toString();
        }
    }

    private Fixtures() {
    }
}
