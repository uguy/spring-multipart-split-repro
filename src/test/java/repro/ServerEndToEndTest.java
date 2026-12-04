package repro;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The same bug through a real WebFlux server on Reactor Netty. The client is a plain socket that sends the body with
 * chunked transfer encoding and pauses between chunks, so the server reads each chunk as a separate buffer: the cut
 * is under the client's control, not a matter of luck.
 */
class ServerEndToEndTest {

    private static DisposableServer server;

    @BeforeAll
    static void startServer() {
        var routes = RouterFunctions.route()
                .POST("/upload", request -> request.multipartData()
                        .flatMap(parts -> ServerResponse.ok().bodyValue("parts=" + parts.size())))
                .build();
        server = HttpServer.create().host("localhost").port(0)
                .handle(new ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(routes))).bindNow();
    }

    @AfterAll
    static void stopServer() {
        server.disposeNow();
    }

    /** Sends the chunks as separate HTTP chunks, each flushed and followed by a pause; returns the status code. */
    private static int post(List<byte[]> chunks) throws IOException, InterruptedException {
        try (var socket = new Socket("localhost", server.port())) {
            socket.setTcpNoDelay(true);
            var out = socket.getOutputStream();
            out.write(("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary="
                    + Fixtures.BOUNDARY + "\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            for (byte[] chunk : chunks) {
                out.write((Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(chunk);
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                Thread.sleep(15);
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String status = reader.readLine();
            reader.lines().forEach(line -> { });
            return Integer.parseInt(status.split(" ")[1]);
        }
        catch (java.net.SocketException | java.io.UncheckedIOException reset) {
            return -1; // the server dropped the connection instead of answering
        }
    }

    @Test
    void a_body_cut_inside_a_delimiter_suffix_is_parsed() throws Exception {
        var body = Fixtures.bodies().filter(b -> b.label().equals("two text fields")).findFirst().orElseThrow();
        int cut = Fixtures.cutsInsideDelimiterSuffix(body.bytes()).get(1);

        assertThat(post(Fixtures.cutAt(body.bytes(), cut))).as("status when the second chunk starts at byte %d", cut).isEqualTo(200);
    }

    /** Control: the same body cut anywhere else works, so the 500 above is about the cut and not the endpoint. */
    @Test
    void a_body_cut_elsewhere_is_parsed() throws Exception {
        var body = Fixtures.bodies().filter(b -> b.label().equals("two text fields")).findFirst().orElseThrow();
        int cut = Fixtures.cutsInsideDelimiterSuffix(body.bytes()).get(1) + 5;

        assertThat(post(Fixtures.cutAt(body.bytes(), cut))).isEqualTo(200);
    }

    /**
     * A request that hits the bug must not keep the buffer it was reading: a pooled direct buffer that is never
     * released is memory that is never given back. Netty's leak detector (paranoid here, see the pom) reports such a
     * buffer once it has been garbage collected and another buffer is allocated, so the test fails requests, forces
     * collections, and keeps making requests until the detector speaks or the attempts run out.
     */
    @Test
    void requests_that_hit_the_bug_do_not_leak_buffers() throws Exception {
        var body = Fixtures.withLargeSecondField(20_000);
        int cut = Fixtures.cutsInsideDelimiterSuffix(body.bytes()).get(1);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        var detectorLog = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(io.netty.util.ResourceLeakDetector.class);
        detectorLog.addAppender(appender);
        try {
            for (int i = 0; i < 20; i++) {
                post(Fixtures.cutAt(body.bytes(), cut + 5)); // control: parsed and released
            }
            assertThat(appender.list).as("leak reports after requests that parse fine").isEmpty();

            for (int i = 0; i < 20; i++) {
                post(Fixtures.cutAt(body.bytes(), cut)); // the bug
            }
            for (int attempt = 0; attempt < 20 && appender.list.isEmpty(); attempt++) {
                System.gc();
                Thread.sleep(100);
                post(Fixtures.cutAt(body.bytes(), cut + 5)); // allocating a buffer is what makes the detector report
            }
            assertThat(appender.list.stream().map(event -> event.getFormattedMessage()).toList())
                    .as("Netty leak reports after 20 requests whose body was cut inside a delimiter suffix")
                    .isEmpty();
        }
        finally {
            detectorLog.detachAppender(appender);
        }
    }
}
