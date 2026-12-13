package de.blinkt.openvpn.core;

import org.junit.Test;

import java.io.StringReader;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ConfigParserInputLimitsTest {

    @Test
    public void rejectsAnOverlongLineBeforeBuildingTheWholeLine() throws Exception {
        String input = "#" + repeat("x", 70_000);
        assertRejected(input, "line exceeds");
    }

    @Test
    public void rejectsAnOverlongInlineLineBeforeBuildingTheWholeLine() throws Exception {
        String input = "<ca>\\n" + repeat("x", 70_000) + "\\n</ca>\\n";
        assertRejected(input, "line exceeds");
    }

    @Test
    public void acceptsLfCrLfAndCrLineEndings() throws Exception {
        new ConfigParser().parseConfig(new StringReader("# one\\r# two\\r\\n# three\\n"));
    }

    @Test
    public void totalConfigBudgetCountsUtf8BytesNotOnlyJavaCharacters() throws Exception {
        StringBuilder input = new StringBuilder();
        String payload = repeat("界", 40_000);
        for (int i = 0; i < 18; i++)
            input.append("#").append(payload).append('\n');
        assertRejected(input.toString(), "Config exceeds");
    }

    @Test
    public void inlineBlockBudgetCountsUtf8Bytes() throws Exception {
        StringBuilder input = new StringBuilder("<ca>\n");
        String payload = repeat("界", 40_000);
        for (int i = 0; i < 9; i++)
            input.append(payload).append('\n');
        input.append("</ca>\n");
        assertRejected(input.toString(), "Inline block exceeds");
    }

    private static void assertRejected(String input, String expectedMessage) throws Exception {
        try {
            new ConfigParser().parseConfig(new StringReader(input));
            fail("Expected ConfigParseError");
        } catch (ConfigParser.ConfigParseError expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(expectedMessage));
        }
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int i = 0; i < count; i++)
            result.append(value);
        return result.toString();
    }
}
