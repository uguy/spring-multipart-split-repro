package repro;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * When parsing fails, the buffers the parser was handed must still be released: a pooled Netty buffer that is not
 * released is direct memory that is never given back. This is what turns a parsing failure into a resource problem.
 */
class BufferReleaseTest {

    private static final Fixtures.Body BODY = Fixtures.bodies().filter(b -> b.label().equals("two text fields")).findFirst().orElseThrow();

    /** Parses the body in the given chunks and returns the reference count of every pooled buffer handed to the parser. */
    private static List<Integer> refCountsAfterParsing(List<byte[]> chunks, boolean[] failed) {
        var factory = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
        var tracked = new ArrayList<ByteBuf>();
        var buffers = Flux.fromIterable(chunks).map(chunk -> {
            var buffer = Fixtures.buffer(factory, chunk);
            tracked.add(NettyDataBufferFactory.toByteBuf(buffer));
            return buffer;
        });
        try {
            Fixtures.parseBuffers(buffers);
            failed[0] = false;
        }
        catch (RuntimeException e) {
            failed[0] = true;
        }
        return tracked.stream().map(ByteBuf::refCnt).toList();
    }

    /** Control: the harness sees a clean release when the parse works. */
    @Test
    void a_successful_parse_releases_every_buffer() {
        var failed = new boolean[1];
        var counts = refCountsAfterParsing(Fixtures.cutAt(BODY.bytes(), 20), failed);
        assertThat(failed[0]).isFalse();
        assertThat(counts).containsOnly(0);
    }

    @Test
    void a_parse_that_fails_on_a_split_suffix_still_releases_every_buffer() {
        for (int cut : Fixtures.cutsInsideDelimiterSuffix(BODY.bytes())) {
            var failed = new boolean[1];
            var counts = refCountsAfterParsing(Fixtures.cutAt(BODY.bytes(), cut), failed);
            // Whether it fails (stock Spring) or not (fixed), nothing may stay allocated
            assertThat(counts).as("reference counts of the two buffers after a cut@%d (parse failed: %s)", cut, failed[0])
                    .containsOnly(0);
        }
    }
}
