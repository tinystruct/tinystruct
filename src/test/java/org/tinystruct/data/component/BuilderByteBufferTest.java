package org.tinystruct.data.component;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class BuilderByteBufferTest {

    private static byte[] toBytes(ByteBuffer buf) {
        assertEquals(0, buf.position(), "ByteBuffer should be positioned at 0");
        assertTrue(buf.hasArray(), "ByteBuffer should be array-backed for zero-copy");
        byte[] out = new byte[buf.remaining()];
        buf.get(out);
        return out;
    }

    private static void assertMatchesToString(Struct struct) {
        byte[] expected = struct.toString().getBytes(StandardCharsets.UTF_8);
        byte[] actual = toBytes(struct.toByteBuffer());
        assertArrayEquals(expected, actual,
                () -> "Mismatch!\nExpected: " + new String(expected, StandardCharsets.UTF_8)
                        + "\nActual:   " + new String(actual, StandardCharsets.UTF_8));
    }

    @Test
    void emptyBuilderAndBuilders() {
        assertMatchesToString(new Builder());
        assertMatchesToString(new Builders());
        assertEquals("{}", new String(toBytes(new Builder().toByteBuffer()), StandardCharsets.UTF_8));
        assertEquals("[]", new String(toBytes(new Builders().toByteBuffer()), StandardCharsets.UTF_8));
    }

    @Test
    void singleValueBuilders() {
        assertMatchesToString(new Builder("hello"));
        assertMatchesToString(new Builder("中文🚀\t\n\r\f\"\\\u0000\u0007\u001F"));
        assertMatchesToString(new Builder(0));
        assertMatchesToString(new Builder(42));
        assertMatchesToString(new Builder(-1));
        assertMatchesToString(new Builder(Integer.MIN_VALUE));
        assertMatchesToString(new Builder(Integer.MAX_VALUE));
        assertMatchesToString(new Builder(Long.MIN_VALUE));
        assertMatchesToString(new Builder(Long.MAX_VALUE));
        assertMatchesToString(new Builder(new BigDecimal("12345.6789")));
        assertMatchesToString(new Builder(true));
        assertMatchesToString(new Builder(false));
        assertMatchesToString(Builder.ofNull());
        assertMatchesToString(new Builder(new Object[]{"a\"b", 'x', '\n', 1, null, new int[]{2, 3}}));
    }

    @Test
    void nestedBuilderAndBuildersWithEscapingAndUtf8() {
        Builder child = new Builder();
        child.put("cjk", "你好世界");
        child.put("emoji", "🎉🔥👨‍👩‍👧‍👦");
        child.put("latin2byte", "café naïve résumé Ω");
        child.put("escapes", "quote:\" slash:\\ tab:\t nl:\n cr:\r ff:\f ctrl:\u0001\u001B");
        child.put("intMin", Integer.MIN_VALUE);
        child.put("intMax", Integer.MAX_VALUE);
        child.put("longMin", Long.MIN_VALUE);
        child.put("longMax", Long.MAX_VALUE);
        child.put("boolT", true);
        child.put("boolF", false);
        child.put("nullVal", null);
        child.put(null, "nullKeyValue");
        child.put("intArr", new int[]{1, -2, 3});
        child.put("charArr", new char[]{'a', '"', '\\', '\n', '中', '\u0002'});
        child.put("nestedArr", new int[][]{{1, 2}, {3, 4}});

        Builder customSub = new Builder() {
            @Override
            public String toString() {
                return "{\"custom\":true}";
            }
        };

        Builders list = new Builders();
        list.add(child);
        list.add(new Builder("item-2"));
        list.add(Builder.ofNull());
        list.add(customSub);

        Builder root = new Builder();
        root.put("key\"with\\escape", "val");
        root.put("items", list);
        root.put("sub", customSub);
        root.put("mixedArray", new Object[]{new Builder("b"), list, 99, 100L, true, 'z', null});

        assertMatchesToString(root);
        assertMatchesToString(list);
    }

    @Test
    void unpairedSurrogatesMatchStringGetBytesUtf8() {
        Builder b = new Builder();
        b.put("highOnly", "a\uD83Db");
        b.put("lowOnly", "a\uDC00b");
        b.put("highAtEnd", "abc\uD83D");
        b.put("charSurrogate", new char[]{'\uD800', '\uDFFF'});
        assertMatchesToString(b);
    }

    @Test
    void largePayloadExercisesBufferGrowth() {
        Builders list = new Builders();
        for (int i = 0; i < 1000; i++) {
            Builder item = new Builder();
            item.put("id", i);
            item.put("ts", 1_700_000_000_000L + i);
            item.put("name", "用户-" + i + "-🚀");
            item.put("active", (i & 1) == 0);
            list.add(item);
        }
        assertMatchesToString(list);
    }

    @Test
    void asciiStringDoesNotOverAllocateSixX() {
        String ascii = "a".repeat(100_000);
        Builder b = new Builder();
        b.put("data", ascii);

        ByteBuffer buf = b.toByteBuffer();
        int remaining = buf.remaining();
        assertTrue(buf.capacity() <= remaining * 2 + 512,
                "Expected lazy growth without 6x over-allocation, capacity=" + buf.capacity() + ", remaining=" + remaining);
        assertMatchesToString(b);
    }

    @Test
    void randomizedFuzzParityWithToString() {
        Random rng = new Random(20261219L);
        String[] sampleStrings = {
                "", "simple", "with \"quotes\" and \\slashes\\",
                "ctrl:\u0000\u0001\u0008\t\n\f\r\u001F",
                "中文测试", "café naïve Ω", "emoji 🚀🎉👨‍👩‍👧‍👦",
                "mix-a\"b\n中🚀\u0003-end"
        };

        for (int trial = 0; trial < 50; trial++) {
            Builder root = new Builder();
            int fields = 1 + rng.nextInt(12);
            for (int f = 0; f < fields; f++) {
                String key = sampleStrings[rng.nextInt(sampleStrings.length)] + "_" + f;
                int kind = rng.nextInt(9);
                switch (kind) {
                    case 0 -> root.put(key, sampleStrings[rng.nextInt(sampleStrings.length)]);
                    case 1 -> root.put(key, rng.nextInt());
                    case 2 -> root.put(key, rng.nextLong());
                    case 3 -> root.put(key, rng.nextBoolean());
                    case 4 -> root.put(key, null);
                    case 5 -> root.put(key, rng.nextDouble());
                    case 6 -> root.put(key, new int[]{rng.nextInt(), rng.nextInt()});
                    case 7 -> {
                        Builder nested = new Builder();
                        nested.put("n", sampleStrings[rng.nextInt(sampleStrings.length)]);
                        nested.put("v", rng.nextInt());
                        root.put(key, nested);
                    }
                    default -> {
                        Builders arr = new Builders();
                        int count = rng.nextInt(4);
                        for (int j = 0; j < count; j++) {
                            arr.add(j % 2 == 0
                                    ? new Builder(sampleStrings[rng.nextInt(sampleStrings.length)])
                                    : new Builder(rng.nextInt()));
                        }
                        root.put(key, arr);
                    }
                }
            }
            assertMatchesToString(root);
        }
    }
}
