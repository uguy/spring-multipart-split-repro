package repro;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A network read can end anywhere, so a multipart body must parse the same wherever it is cut into buffers.
 * These tests cut a valid body in two, at every possible position, and expect the parts that were sent.
 */
class SplitPositionsTest {

    static Stream<org.junit.jupiter.params.provider.Arguments> everything() {
        return Fixtures.factories().flatMap(factory -> Fixtures.bodies()
                .map(body -> org.junit.jupiter.params.provider.Arguments.of(factory, body)));
    }

    @ParameterizedTest(name = "[{index}] {0} / {1}")
    @MethodSource("everything")
    void a_body_cut_in_two_anywhere_parses_to_what_was_sent(Fixtures.Factory factory, Fixtures.Body body) {
        var failures = new ArrayList<String>();
        for (int cut = 1; cut < body.bytes().length; cut++) {
            String problem = Fixtures.outcome(body, factory.supplier().get(), Fixtures.cutAt(body.bytes(), cut));
            if (problem != null) {
                failures.add("cut@" + cut + " -> " + problem);
            }
        }
        assertThat(failures)
                .as("%d of %d two-buffer cuts of '%s' fail", failures.size(), body.bytes().length - 1, body.label())
                .isEmpty();
    }

    /** Documents which cuts are the problem: exactly the ones between the two bytes of the suffix after a delimiter. */
    @ParameterizedTest(name = "[{index}] {0} / {1}")
    @MethodSource("everything")
    void only_cuts_inside_a_delimiter_suffix_are_affected(Fixtures.Factory factory, Fixtures.Body body) {
        var unexpected = new ArrayList<Integer>();
        var suffixCuts = Fixtures.cutsInsideDelimiterSuffix(body.bytes());
        for (int cut = 1; cut < body.bytes().length; cut++) {
            boolean failed = Fixtures.outcome(body, factory.supplier().get(), Fixtures.cutAt(body.bytes(), cut)) != null;
            if (failed && !suffixCuts.contains(cut)) {
                unexpected.add(cut);
            }
        }
        assertThat(unexpected).as("failing cuts that are not inside a delimiter suffix").isEmpty();
    }

    /** Sanity check of the harness itself: it must find the cuts it claims are the problem. */
    @Test
    void the_harness_finds_one_suffix_cut_per_delimiter() {
        var body = Fixtures.bodies().filter(b -> b.label().equals("two text fields")).findFirst().orElseThrow();
        // opening delimiter of 2 parts + closing delimiter: 3 suffixes
        assertThat(Fixtures.cutsInsideDelimiterSuffix(body.bytes())).hasSize(3);
    }
}
