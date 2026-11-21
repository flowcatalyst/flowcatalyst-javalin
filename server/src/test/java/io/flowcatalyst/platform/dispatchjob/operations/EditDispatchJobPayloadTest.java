package io.flowcatalyst.platform.dispatchjob.operations;

import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The payload edit's rules that need no database (spec §2.5; Go `edit_payload_test.go`:
/// `TestEditPayloadValidate`, `TestIsJSONType`, `TestDigest`): the validate phase in Go's
/// order with Go's codes, the JSON media types, the one-value JSON check and the digest.
class EditDispatchJobPayloadTest {

    /// The cap the edit has with the switch off and no store: the inline maximum, 1 MiB.
    private static final long CAP = PayloadService.none().maxPayloadBytes();

    static Stream<Arguments> commands() {
        String atCap = "a".repeat((int) CAP);
        // 2 bytes a character: as many characters as the cap allows bytes, so twice the cap in bytes.
        String overCapInBytesOnly = "é".repeat((int) CAP);
        return Stream.of(
                Arguments.of("ok", new EditPayloadCommand("x", "{\"a\":1}", null), null),
                Arguments.of("no id", new EditPayloadCommand(null, "{}", null), "ID_REQUIRED"),
                Arguments.of("blank id", new EditPayloadCommand("  ", "{}", null), "ID_REQUIRED"),
                Arguments.of("no payload", new EditPayloadCommand("x", null, null), "PAYLOAD_REQUIRED"),
                Arguments.of("empty payload", new EditPayloadCommand("x", "", null), "PAYLOAD_REQUIRED"),
                Arguments.of("too large", new EditPayloadCommand("x", atCap + "a", "text/plain"), "PAYLOAD_TOO_LARGE"),
                Arguments.of("at the cap", new EditPayloadCommand("x", atCap, "text/plain"), null),
                Arguments.of("over the cap in UTF-8 bytes, under it in characters",
                        new EditPayloadCommand("x", overCapInBytesOnly, "text/plain"), "PAYLOAD_TOO_LARGE"),
                Arguments.of("an unpaired high surrogate", new EditPayloadCommand("x", "a\ud800b", "text/plain"), "PAYLOAD_NOT_UTF8"),
                Arguments.of("an unpaired low surrogate", new EditPayloadCommand("x", "\udc00", "text/plain"), "PAYLOAD_NOT_UTF8"),
                Arguments.of("a high surrogate at the end", new EditPayloadCommand("x", "a\ud83d", "text/plain"), "PAYLOAD_NOT_UTF8"),
                Arguments.of("a NUL", new EditPayloadCommand("x", "a\u0000b", "text/plain"), "PAYLOAD_NOT_UTF8"),
                Arguments.of("a paired surrogate", new EditPayloadCommand("x", "\"😀\"", null), null),
                Arguments.of("blank content type", new EditPayloadCommand("x", "<a/>", "  "), "CONTENT_TYPE_INVALID"),
                Arguments.of("content type without slash", new EditPayloadCommand("x", "<a/>", "xml"), "CONTENT_TYPE_INVALID"),
                Arguments.of("content type of 101 bytes",
                        new EditPayloadCommand("x", "<a/>", "a/" + "b".repeat(99)), "CONTENT_TYPE_INVALID"),
                Arguments.of("content type of 100 bytes", new EditPayloadCommand("x", "<a/>", "a/" + "b".repeat(98)), null),
                Arguments.of("content type trimmed", new EditPayloadCommand("x", "<a/>", "  application/xml  "), null),
                Arguments.of("xml", new EditPayloadCommand("x", "<a/>", "application/xml"), null));
    }

    /// Mutants: each check removed, the size counted in characters, the order changed (a
    /// too-large payload that is also not text answers `PAYLOAD_TOO_LARGE` first, below).
    @ParameterizedTest(name = "{0}")
    @MethodSource("commands")
    void validateRefusesWithGosCodes(String name, EditPayloadCommand cmd, String code) {
        if (code == null) {
            assertThatCode(() -> EditDispatchJobPayload.validate(cmd, CAP)).doesNotThrowAnyException();
            return;
        }
        assertThatThrownBy(() -> EditDispatchJobPayload.validate(cmd, CAP))
                .isInstanceOfSatisfying(UseCaseException.class, e -> {
                    assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
                    assertThat(e.error().code()).isEqualTo(code);
                });
    }

    @Test
    void theChecksRunInGosOrder() {
        String tooLargeAndNotText = "\u0000".repeat((int) CAP + 1);
        assertThatThrownBy(() -> EditDispatchJobPayload.validate(new EditPayloadCommand(" ", "", "xml"), CAP))
                .hasMessageContaining("ID_REQUIRED");
        assertThatThrownBy(() -> EditDispatchJobPayload.validate(new EditPayloadCommand("x", "", "xml"), CAP))
                .hasMessageContaining("PAYLOAD_REQUIRED");
        assertThatThrownBy(() -> EditDispatchJobPayload.validate(new EditPayloadCommand("x", tooLargeAndNotText, "xml"), CAP))
                .hasMessageContaining("PAYLOAD_TOO_LARGE");
        assertThatThrownBy(() -> EditDispatchJobPayload.validate(new EditPayloadCommand("x", "\u0000", "xml"), CAP))
                .hasMessageContaining("PAYLOAD_NOT_UTF8");
    }

    /// The cap is the one the operation is given (the payload service's largest payload),
    /// not a constant: 16 bytes refuses 17.
    @Test
    void theCapIsTheGivenOne() {
        assertThatCode(() -> EditDispatchJobPayload.validate(new EditPayloadCommand("x", "a".repeat(16), "text/plain"), 16))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> EditDispatchJobPayload.validate(new EditPayloadCommand("x", "a".repeat(17), "text/plain"), 16))
                .hasMessageContaining("PAYLOAD_TOO_LARGE").hasMessageContaining("16-byte limit");
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', value = {
            "application/json | true",
            "Application/JSON; charset=utf-8 | true",
            "application/vnd.api+json | true",
            "  application/json  ;x=y | true",
            "application/xml | false",
            "text/plain | false",
            "application/jsonx | false",
            "application/json-seq | false"})
    void isJsonTypeIsApplicationJsonOrAJsonSuffix(String contentType, boolean json) {
        assertThat(EditDispatchJobPayload.isJsonType(contentType)).isEqualTo(json);
    }

    /// Go's `json.Valid`: one value, nothing after it; a repeated key is valid JSON.
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{} | true",
            "{\"a\":1,\"a\":2} | true",
            "\"text\" | true",
            "123 | true",
            "null | true",
            "[1,2] | true",
            "{not json | false",
            "{nope | false",
            "{} x | false",
            "{}{} | false",
            "[1, | false",
            "'single' | false"})
    void isJsonIsExactlyOneValue(String text, boolean json) {
        assertThat(EditDispatchJobPayload.isJson(text)).isEqualTo(json);
    }

    @Test
    void isJsonRefusesNoValueAtAll() {
        assertThat(EditDispatchJobPayload.isJson("")).isFalse();
        assertThat(EditDispatchJobPayload.isJson("   ")).isFalse();
    }

    @Test
    void digestIsLowerCaseHexSha256() {
        assertThat(EditDispatchJobPayload.digest("abc".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(EditDispatchJobPayload.digest(new byte[0]))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }

    /// The command never prints its payload (it is logged by nothing, but a record's
    /// default `toString` would carry it into any log or exception message).
    @Test
    void theCommandNeverPrintsItsPayload() {
        var cmd = new EditPayloadCommand("job-1", "{\"email\":\"someone@example.com\"}", null);
        assertThat(cmd.toString()).doesNotContain("example.com").contains("job-1");
        assertThat(cmd.auditMaskedFields()).containsExactly("payload");
    }
}
