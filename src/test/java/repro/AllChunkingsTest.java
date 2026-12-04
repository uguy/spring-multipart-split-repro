package repro;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Beyond two buffers: every three-buffer cut, and a body that arrives one byte at a time (the harshest network). */
class AllChunkingsTest {

    static Stream<org.junit.jupiter.params.provider.Arguments> everything() {
        return Fixtures.factories().flatMap(factory -> Fixtures.bodies()
                .map(body -> org.junit.jupiter.params.provider.Arguments.of(factory, body)));
    }

    /** Three-buffer cuts are quadratic in the body size: the smaller bodies, on a pooled and a heap buffer, are enough. */
    static Stream<org.junit.jupiter.params.provider.Arguments> smallBodies() {
        return Fixtures.factories().filter(factory -> !factory.label().equals("netty-unpooled"))
                .flatMap(factory -> Fixtures.bodies().filter(body -> !body.label().startsWith("file"))
                        .map(body -> org.junit.jupiter.params.provider.Arguments.of(factory, body)));
    }

    @ParameterizedTest(name = "[{index}] {0} / {1}")
    @MethodSource("everything")
    void a_body_arriving_one_byte_at_a_time_parses_to_what_was_sent(Fixtures.Factory factory, Fixtures.Body body) {
        String problem = Fixtures.outcome(body, factory.supplier().get(), Fixtures.oneByteEach(body.bytes()));
        assertThat(problem).as("one byte per buffer, '%s'", body.label()).isNull();
    }

    @ParameterizedTest(name = "[{index}] {0} / {1}")
    @MethodSource("smallBodies")
    void a_body_cut_in_three_anywhere_parses_to_what_was_sent(Fixtures.Factory factory, Fixtures.Body body) {
        var failures = new ArrayList<String>();
        int length = body.bytes().length;
        int total = 0;
        for (int first = 1; first < length - 1; first++) {
            for (int second = first + 1; second < length; second++) {
                total++;
                String problem = Fixtures.outcome(body, factory.supplier().get(), Fixtures.cutAt(body.bytes(), first, second));
                if (problem != null) {
                    failures.add("cuts@" + first + "," + second);
                }
            }
        }
        assertThat(failures).as("%d of %d three-buffer cuts of '%s' fail", failures.size(), total, body.label()).isEmpty();
    }
}
