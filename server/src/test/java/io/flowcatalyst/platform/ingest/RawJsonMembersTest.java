package io.flowcatalyst.platform.ingest;

import io.flowcatalyst.platform.ingest.api.IngestApi;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The bytes of a request body's member exactly as sent (payload-store spec, "Writers"):
/// what the payload table stores for an event's data. Each case is a body the platform
/// mapper accepts, and the bytes found must be the member's own, character for character.
class RawJsonMembersTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Test
    void theTopLevelMemberIsTheBytesSentWithSpacingOrderRepeatsAndNumbersKept() {
        String data = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2, \"big\": 123456789012345678901234567890, \"f\": 1.50e+3}";
        String body = "{ \"eventType\" : \"a:b:c:d\",\n  \"data\" :  " + data + "  ,\"source\":\"s\" }";
        assertThat(text(RawJsonMembers.member(utf8(body), "data"))).isEqualTo(data);
    }

    @Test
    void stringsHoldingDelimitersAndEscapesDoNotEndAValueEarly() {
        String data = "{\"s\":\"a}b]c,d\\\"e\\\\\",\"t\":\"{[\"}";
        String body = "{\"first\":\"x\\\"data\\\":1\",\"data\":" + data + "}";
        assertThat(text(RawJsonMembers.member(utf8(body), "data"))).isEqualTo(data);
    }

    @Test
    void scalarsArraysAndAnAbsentMember() {
        assertThat(text(RawJsonMembers.member(utf8("{\"data\":42 }"), "data"))).isEqualTo("42");
        assertThat(text(RawJsonMembers.member(utf8("{\"data\":-1.5e3,\"x\":1}"), "data"))).isEqualTo("-1.5e3");
        assertThat(text(RawJsonMembers.member(utf8("{\"data\":true}"), "data"))).isEqualTo("true");
        assertThat(text(RawJsonMembers.member(utf8("{\"data\":null}"), "data"))).isEqualTo("null");
        assertThat(text(RawJsonMembers.member(utf8("{\"data\":\"a b\"}"), "data"))).isEqualTo("\"a b\"");
        assertThat(text(RawJsonMembers.member(utf8("{\"data\":[1, {\"a\":[]}] }"), "data"))).isEqualTo("[1, {\"a\":[]}]");
        assertThat(RawJsonMembers.member(utf8("{\"other\":{\"data\":1}}"), "data")).as("only the top level").isNull();
        assertThat(RawJsonMembers.member(utf8("{}"), "data")).isNull();
        assertThat(RawJsonMembers.member(utf8("[1]"), "data")).isNull();
    }

    @Test
    void aRepeatedMemberIsReadAsTheMapperReadsIt() {
        String body = "{\"eventType\":\"t\",\"data\":{\"first\":1},\"data\":{\"second\":2}}";
        var req = Json.MAPPER.readValue(body, IngestApi.CreateEventRequest.class);
        JsonNode fromRaw = Json.MAPPER.readTree(RawJsonMembers.member(utf8(body), "data"));
        assertThat(fromRaw).as("the member the request record holds").isEqualTo(req.data());
        assertThat(fromRaw.has("second")).isTrue();
    }

    @Test
    void anEscapedMemberNameIsTheNameItSpells() {
        String body = "{\"d\\u0061ta\":{\"k\":1}}";
        assertThat(text(RawJsonMembers.member(utf8(body), "data"))).isEqualTo("{\"k\":1}");
    }

    @Test
    void aByteOrderMarkIsSkipped() {
        byte[] body = utf8("﻿{\"data\":{\"k\":1}}");
        assertThat(text(RawJsonMembers.member(body, "data"))).isEqualTo("{\"k\":1}");
    }

    @Test
    void bytesThatAreNotUtf8AreKeptAsTheyArrived() {
        // An overlong NUL (C0 80) inside a string: the body decodes with a replacement
        // character, the member's bytes are what was sent (and the payload service refuses
        // them as not text).
        byte[] body = {'{', '"', 'd', 'a', 't', 'a', '"', ':', '{', '"', 'k', '"', ':', '"', (byte) 0xC0, (byte) 0x80,
                '"', '}', '}'};
        assertThat(RawJsonMembers.member(body, "data"))
                .containsExactly('{', '"', 'k', '"', ':', '"', (byte) 0xC0, (byte) 0x80, '"', '}');
    }

    @Test
    void eachItemsMemberInOrderWithNullWhereAnItemHasNone() {
        String body = "{\"items\":[ {\"data\": {\"b\":1, \"a\":2}}, {\"type\":\"x\"}, 7, {\"id\":\"i\",\"data\":\"{\\\"e\\\":1}\"} ],"
                + "\"data\":{\"top\":1}}";
        List<byte[]> each = RawJsonMembers.eachMember(utf8(body), "items", "data");
        assertThat(each).hasSize(4);
        assertThat(text(each.get(0))).isEqualTo("{\"b\":1, \"a\":2}");
        assertThat(each.get(1)).isNull();
        assertThat(each.get(2)).isNull();
        assertThat(text(each.get(3))).isEqualTo("\"{\\\"e\\\":1}\"");
        assertThat(RawJsonMembers.eachMember(utf8("{\"items\":[]}"), "items", "data")).isEmpty();
        assertThat(RawJsonMembers.eachMember(utf8("{\"items\":null}"), "items", "data")).isEmpty();
        assertThat(RawJsonMembers.eachMember(utf8("{}"), "items", "data")).isEmpty();
    }

    @Test
    void anEncodedItemStoresTheValuesOwnTextAndAnyOtherItemItsBytes() {
        String body = "{\"items\":[{\"data\":\" {\\\"b\\\": 1,\\\"a\\\":2} \"},{\"data\":{\"b\": 1}},{\"data\":\"hello\"}]}";
        var req = Json.MAPPER.readValue(body, IngestApi.BatchRequest.class);
        List<byte[]> raws = RawJsonMembers.eachMember(utf8(body), "items", "data");
        assertThat(text(EncodedJson.storedBytes(req.items().get(0).data(), raws.get(0))))
                .as("unwrapped: the encoded text less its surrounding spaces").isEqualTo("{\"b\": 1,\"a\":2}");
        assertThat(text(EncodedJson.storedBytes(req.items().get(1).data(), raws.get(1))))
                .as("a value sent as itself: its bytes").isEqualTo("{\"b\": 1}");
        assertThat(text(EncodedJson.storedBytes(req.items().get(2).data(), raws.get(2))))
                .as("a string meant as a string: kept as sent").isEqualTo("\"hello\"");
    }

    @Test
    void aBodyThatIsNotJsonIsRefused() {
        assertThatThrownBy(() -> RawJsonMembers.member(utf8("{\"data\":"), "data"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RawJsonMembers.member(utf8("{\"data\" 1}"), "data"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
