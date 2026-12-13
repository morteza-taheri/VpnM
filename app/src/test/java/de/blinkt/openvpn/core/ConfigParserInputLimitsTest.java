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
        String input = "<ca>\n" + repeat("x", 70_000) + "\n</ca>\n";
        assertRejected(input, "line exceeds");
    }

    @Test
    public void acceptsLineAtTheConfiguredCharacterLimit() throws Exception {
        new ConfigParser().parseConfig(new StringReader("option " + repeat("x", 65_529) + "\n"));
    }

    @Test
    public void rejectsConfigAboveTheGlobalLineLimit() throws Exception {
        StringBuilder input = new StringBuilder();
        for (int i = 0; i < 20_001; i++)
            input.append("#\n");
        assertRejected(input.toString(), "lines");
    }

    @Test
    public void rejectsInlineBlockAboveItsLineLimit() throws Exception {
        StringBuilder input = new StringBuilder("<ca>\n");
        for (int i = 0; i < 10_001; i++)
            input.append('\n');
        input.append("</ca>\n");
        assertRejected(input.toString(), "Inline block exceeds");
    }

    @Test
    public void acceptsLfCrLfAndCrLineEndings() throws Exception {
        new ConfigParser().parseConfig(new StringReader("# one\r# two\r\n# three\n"));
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
    public void totalConfigBudgetCountsBothBytesOfCrLfTerminators() throws Exception {
        StringBuilder input = new StringBuilder();
        for (int i = 0; i < 34; i++) {
            int lineLength = i == 33 ? 61_678 : 61_680;
            input.append("#").append(repeat("x", lineLength - 1)).append("\r\n");
        }
        assertRejected(input.toString(), "Config exceeds");
    }

    @Test
    public void inlineBlockBudgetCountsBothBytesOfCrLfTerminators() throws Exception {
        StringBuilder input = new StringBuilder("<ca>\r\n");
        for (int i = 0; i < 17; i++) {
            int lineLength = i == 16 ? 61_679 : 61_680;
            input.append(repeat("x", lineLength)).append("\r\n");
        }
        input.append("</ca>\r\n");
        assertRejected(input.toString(), "Inline block exceeds");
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
