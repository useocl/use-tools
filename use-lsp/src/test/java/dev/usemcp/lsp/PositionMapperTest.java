package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;

import org.eclipse.lsp4j.Position;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link PositionMapper}. Expectations are hand-computed in the
 * comments: USE positions are 1-based line + 1-based code-point column; LSP
 * positions are 0-based line + 0-based UTF-16 code-unit column.
 */
class PositionMapperTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void asciiMapsOneToOneExceptForBase() {
        // "abc def" ; USE column 5 ('d') is 1-based code point 5 -> UTF-16 index 4.
        PositionMapper m = new PositionMapper("abc def\n");
        Position p = m.toLsp(1, 5);
        assertEquals(0, p.getLine());
        assertEquals(4, p.getCharacter());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void accentedCharBeforeColumnStillOneUtf16Unit() {
        // "é = 1" : 'é' (U+00E9) is a single BMP char = 1 UTF-16 unit and 1 code
        // point. USE column 3 is the '=' ; code points: é(1) space(2) =(3).
        // UTF-16 index of the 3rd code point (0-based index 2) = 2.
        PositionMapper m = new PositionMapper("é = 1");
        Position p = m.toLsp(1, 3);
        assertEquals(0, p.getLine());
        assertEquals(2, p.getCharacter());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void surrogatePairBeforeColumnCountsTwoUtf16Units() {
        // "😀 x" : the emoji U+1F600 is ONE code point but TWO UTF-16 units.
        // Code points: 😀(1) space(2) x(3). USE column 3 is 'x'.
        // UTF-16 units before 'x': emoji(2) + space(1) = 3 -> LSP character 3.
        PositionMapper m = new PositionMapper("😀 x");
        Position p = m.toLsp(1, 3);
        assertEquals(0, p.getLine());
        assertEquals(3, p.getCharacter());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void crlfLineEndsDoNotShiftColumns() {
        // Two lines separated by CRLF. The '\r' is part of the terminator, not
        // the line, so line 2 column 1 maps to LSP line 1 character 0.
        PositionMapper m = new PositionMapper("ab\r\ncd\r\n");
        Position p = m.toLsp(2, 1);
        assertEquals(1, p.getLine());
        assertEquals(0, p.getCharacter());
        // And column 2 on line 2 ('d') -> character 1.
        Position q = m.toLsp(2, 2);
        assertEquals(1, q.getLine());
        assertEquals(1, q.getCharacter());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void columnPastEndOfLineIsClampedToLineLength() {
        PositionMapper m = new PositionMapper("ab\ncd\n");
        // USE column 99 on "ab" clamps to UTF-16 length 2.
        Position p = m.toLsp(1, 99);
        assertEquals(0, p.getLine());
        assertEquals(2, p.getCharacter());
    }
}
