package io.flowcatalyst.platform.event;

import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [RawJson]: the data of an event of the new shape reaches a response as the producer
/// sent it, compacted, with nothing else changed (payload-store spec, "Readers").
class RawJsonTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "key order and a repeated key kept, spacing dropped | `{\"z\": 1,\"a\":  [3, 1] , \"z\":2}` | `{\"z\":1,\"a\":[3,1],\"z\":2}`",
            "whitespace inside a string kept                    | `{ \"k\" : \"a  b\\t c\" }`          | `{\"k\":\"a  b\\t c\"}`",
            "an escaped quote does not end the string           | `{\"k\": \"say \\\" x \", \"n\": 1}` | `{\"k\":\"say \\\" x \",\"n\":1}`",
            "an escaped backslash before the closing quote      | `{\"k\": \"a\\\\\" , \"n\" : 2}`     | `{\"k\":\"a\\\\\",\"n\":2}`",
            "number spelling kept                               | `[1.0e2, -0.10, 1E+3]`               | `[1.0e2,-0.10,1E+3]`",
            "a root scalar                                      | ` \"x\" `                            | `\"x\"`",
    })
    void compactsWithoutChangingAnythingElse(String rule, String sent, String expected) {
        assertThat(Json.write(RawJson.of(sent, "test"))).as(rule).isEqualTo(expected);
    }

    @Test
    void lineFeedsTabsAndCarriageReturnsBetweenTokensAreDropped() {
        assertThat(Json.write(RawJson.of("{\n\t\"a\" :\r\n 1\n}", "test"))).isEqualTo("{\"a\":1}");
    }

    @Test
    void blankIsAbsent() {
        assertThat(RawJson.of(null, "c")).isNull();
        assertThat(RawJson.of("  ", "c")).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "not JSON           | `{\"a\":`",
            "two values         | `{\"a\":1} {\"b\":2}`",
            "a trailing comma   | `[1,2,]`",
    })
    void textThatIsNotOneJsonValueIsADataFault(String rule, String text) {
        assertThatThrownBy(() -> RawJson.of(text, "msg_payloads payload p1")).as(rule)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("msg_payloads payload p1");
    }
}
