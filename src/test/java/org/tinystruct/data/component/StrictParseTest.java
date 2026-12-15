package org.tinystruct.data.component;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tinystruct.ApplicationException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link Builder#parseStrict(String)} and {@link Builders#parseStrict(String)}:
 * valid JSON parses exactly as {@code parse(String)} parses it, text that is not JSON is
 * rejected, and the lenient {@code parse(String)} keeps its behavior.
 */
class StrictParseTest {

    // ---------------------------------------------------------------------
    // Valid JSON: same result as the lenient parser
    // ---------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            " \t\r\n{ } \n",
            "{\"a\":1}",
            "{\"a\":\"x\",\"b\":-0.5,\"c\":true,\"d\":false,\"e\":null}",
            "{\"n\":[1,2,[3,[4]],{\"x\":[]}],\"o\":{\"p\":{\"q\":{}}}}",
            "{\"big\":12345678901234567890,\"exp\":1E+2,\"neg\":-1e-7,\"zero\":0}",
            "{\"s\":\"q\\\" b\\\\ s\\/ \\b\\f\\n\\r\\t \\u0041 \\uD83D\\uDE00\"}",
            "{\"\":\"\",\"k,}\":\"v]{\"}",
            "{ \"a\" : [ 1 , \"two\" , null ] , \"b\" : { } }",
            "{\"a\":1,\"a\":2}",
            "{\"emoji\":\"\uD83D\uDE00\",\"cjk\":\"\u4E2D\u6587\"}"
    })
    void validObjectMatchesLenientParse(String json) throws ApplicationException {
        Builder lenient = new Builder();
        lenient.parse(json);
        Builder strict = new Builder();
        strict.parseStrict(json);
        assertEquals(lenient, strict);
        assertEquals(lenient.toString(), strict.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]",
            " [ ] ",
            "[1,-2,3.5,1e3,true,false,null,\"s\"]",
            "[[],[[]],[{}],{\"a\":[1,{\"b\":null}]}]",
            "[\"a,b\",\"c]d\",\"e\\\"f\"]",
            "[ 1 ,\n2\t,\r\n3 ]"
    })
    void validArrayMatchesLenientParse(String json) throws ApplicationException {
        Builders lenient = new Builders();
        lenient.parse(json);
        Builders strict = new Builders();
        strict.parseStrict(json);
        assertEquals(lenient.toString(), strict.toString());
    }

    // ---------------------------------------------------------------------
    // Not JSON: rejected
    // ---------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "", "   ", "{", "{\"a\":1", "{\"a\"}", "{\"a\":}", "{\"a\" 1}", "{\"a\"::1}",
            "{\"a\":1,}", "{,}", "{\"a\":1}}", "{\"a\":1}x", "{\"a\":1}{}", "{'a':1}", "{a:1}",
            "{\"a\":tru}", "{\"a\":True}", "{\"a\":nul}", "{\"a\":NaN}", "{\"a\":Infinity}",
            "{\"a\":-Infinity}", "{\"a\":01}", "{\"a\":-01}", "{\"a\":+1}", "{\"a\":.5}",
            "{\"a\":1.}", "{\"a\":1e}", "{\"a\":1e+}", "{\"a\":0x1}", "{\"a\":1 2}", "{\"a\":-}",
            "{\"a\":/*c*/1}", "{\"a\":\"\\x\"}", "{\"a\":\"\\u12\"}", "{\"a\":\"\\uqqqq\"}",
            "{\"a\":\"tab\there\"}", "{\"a\":\"line\nbreak\"}", "{\"a\":\"nul\u0000\"}",
            "{\"a\":\"unterminated}", "\u000C{}", "{}\u000B", "{\"a\":\uFF11}",
            "[1]", "\"string\"", "1", "null"
    })
    void objectRejectsInvalidInput(String json) {
        assertThrows(ApplicationException.class, () -> new Builder().parseStrict(json));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "[", "]", "[1", "[1,]", "[,1]", "[,]", "[1,,2]", "[1 2]", "[1:2]", "[\"a\":1]",
            "[1]]", "[1]x", "[][]", "[tru]", "[fals]", "[nul]", "[True]", "[NaN]", "[012]",
            "[-]", "[--1]", "[1.2.3]", "[.1]", "[2.e3]", "[1eE2]", "['s']", "[*]", "[<null>]",
            "[\"a\\a\"]", "[\"\\u00A\"]", "[\"a\u0001\"]", "[\"\\\"]", "[\u00A0]", "[1]\u0000",
            "{\"a\":1}", "{\"a\":1},{\"b\":2}", "\"s\"", "1"
    })
    void arrayRejectsInvalidInput(String json) {
        assertThrows(ApplicationException.class, () -> new Builders().parseStrict(json));
    }

    @Test
    void nullInputIsRejected() {
        assertThrows(ApplicationException.class, () -> new Builder().parseStrict(null));
        assertThrows(ApplicationException.class, () -> new Builders().parseStrict(null));
    }

    @Test
    void errorMessageGivesTheIndex() {
        ApplicationException e = assertThrows(ApplicationException.class,
                () -> new Builders().parseStrict("[1,2,]"));
        assertTrue(e.getMessage().contains("index 5"), e.getMessage());
    }

    @Test
    void rejectedInputLeavesTheTargetUnchanged() throws ApplicationException {
        Builder builder = new Builder();
        builder.parseStrict("{\"keep\":1}");
        assertThrows(ApplicationException.class, () -> builder.parseStrict("{\"a\":2,\"b\":tru}"));
        assertEquals("{\"keep\":1}", builder.toString());

        Builders builders = new Builders();
        builders.parseStrict("[1]");
        assertThrows(ApplicationException.class, () -> builders.parseStrict("[2,]"));
        assertEquals("[1]", builders.toString());
    }

    // ---------------------------------------------------------------------
    // Nesting limit
    // ---------------------------------------------------------------------

    @Test
    void nestingUpToTheLimitIsAccepted() throws ApplicationException {
        new Builders().parseStrict(nestedArrays(5), 5);
        new Builder().parseStrict(nestedObjects(5), 5);
        // Objects and arrays mixed: object, array, array, object, array = 5 levels.
        new Builder().parseStrict("{\"a\":[[{\"b\":[1]}]]}", 5);
        new Builders().parseStrict("[{\"a\":[{\"b\":[]}]}]", 5);
    }

    @Test
    void nestingBeyondTheLimitIsRejected() {
        assertThrows(ApplicationException.class, () -> new Builders().parseStrict(nestedArrays(6), 5));
        assertThrows(ApplicationException.class, () -> new Builder().parseStrict(nestedObjects(6), 5));
        assertThrows(ApplicationException.class, () -> new Builder().parseStrict("{\"a\":[[{\"b\":[[1]]}]]}", 5));
    }

    @Test
    void defaultLimitIsOneThousandLevels() throws ApplicationException {
        new Builders().parseStrict(nestedArrays(1000));
        assertThrows(ApplicationException.class, () -> new Builders().parseStrict(nestedArrays(1001)));
    }

    @Test
    void deepInputDoesNotOverflowTheStack() {
        String deep = nestedArrays(100_000);
        assertThrows(ApplicationException.class, () -> new Builders().parseStrict(deep));
        assertThrows(ApplicationException.class, () -> new Builder().parseStrict("{\"a\":" + deep + "}"));
    }

    @Test
    void maxDepthOutsideOneToOneThousandIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Builder().parseStrict("{}", 0));
        assertThrows(IllegalArgumentException.class, () -> new Builders().parseStrict("[]", -1));
        assertThrows(IllegalArgumentException.class, () -> new Builders().parseStrict("[]", 1001));
    }

    // ---------------------------------------------------------------------
    // The lenient parse(String) is unchanged
    // ---------------------------------------------------------------------

    @Test
    void lenientParseStillAcceptsWhatItAcceptedBefore() throws ApplicationException {
        Builders array = new Builders();
        array.parse("[1,,2]");
        assertEquals("[1,2]", array.toString());

        Builders sequence = new Builders();
        sequence.parse("{\"a\":1},{\"b\":2}");
        assertEquals(2, sequence.size());

        Builder object = new Builder();
        object.parse("{\"id\":0,}");
        assertEquals("{\"id\":0}", object.toString());

        Builder empty = new Builder();
        empty.parse("");
        assertTrue(empty.isEmpty());
    }

    private static String nestedArrays(int depth) {
        return "[".repeat(depth) + "]".repeat(depth);
    }

    private static String nestedObjects(int depth) {
        StringBuilder json = new StringBuilder();
        for (int i = 1; i < depth; i++) {
            json.append("{\"a\":");
        }
        json.append("{}");
        json.append("}".repeat(depth - 1));
        return json.toString();
    }
}
