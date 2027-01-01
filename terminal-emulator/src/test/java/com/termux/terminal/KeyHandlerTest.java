package com.termux.terminal;

import android.view.KeyEvent;

import org.junit.Test;

import static com.termux.terminal.KeyHandler.KEYMOD_ALT;
import static com.termux.terminal.KeyHandler.KEYMOD_CTRL;
import static com.termux.terminal.KeyHandler.KEYMOD_NUM_LOCK;
import static com.termux.terminal.KeyHandler.KEYMOD_SHIFT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class KeyHandlerTest {

    @Test
    public void arrowKeysAndHomeEnd_normalAppCursorAndAllModifierCombinations() {
        int[] keyCodes = {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END,
        };
        char[] finals = {'A', 'B', 'C', 'D', 'H', 'F'};

        int[] mods = {
            KEYMOD_SHIFT,
            KEYMOD_ALT,
            KEYMOD_SHIFT | KEYMOD_ALT,
            KEYMOD_CTRL,
            KEYMOD_SHIFT | KEYMOD_CTRL,
            KEYMOD_ALT | KEYMOD_CTRL,
            KEYMOD_SHIFT | KEYMOD_ALT | KEYMOD_CTRL,
        };
        int[] xtermModCodes = {2, 3, 4, 5, 6, 7, 8};

        for (int i = 0; i < keyCodes.length; i++) {
            int code = keyCodes[i];
            char f = finals[i];
            assertEquals("\033[" + f, KeyHandler.getCode(code, 0, false, false));
            assertEquals("\033O" + f, KeyHandler.getCode(code, 0, true, false));
            // NumLock alone is stripped before modifier encoding.
            assertEquals("\033[" + f, KeyHandler.getCode(code, KEYMOD_NUM_LOCK, false, false));
            assertEquals("\033O" + f, KeyHandler.getCode(code, KEYMOD_NUM_LOCK, true, false));

            for (int m = 0; m < mods.length; m++) {
                String expected = "\033[1;" + xtermModCodes[m] + f;
                assertEquals(expected, KeyHandler.getCode(code, mods[m], false, false));
                assertEquals(expected, KeyHandler.getCode(code, mods[m], true, true));
                assertEquals(expected, KeyHandler.getCode(code, mods[m] | KEYMOD_NUM_LOCK, false, false));
            }
        }
    }

    @Test
    public void functionKeysF1ThroughF12_unmodifiedAndModified() {
        // F1-F4: SS3 when unmodified, CSI 1;<mod><P-S> when modified.
        int[] f1ToF4 = {
            KeyEvent.KEYCODE_F1,
            KeyEvent.KEYCODE_F2,
            KeyEvent.KEYCODE_F3,
            KeyEvent.KEYCODE_F4,
        };
        char[] ss3Finals = {'P', 'Q', 'R', 'S'};
        for (int i = 0; i < f1ToF4.length; i++) {
            assertEquals("\033O" + ss3Finals[i], KeyHandler.getCode(f1ToF4[i], 0, false, false));
            assertEquals("\033[1;2" + ss3Finals[i], KeyHandler.getCode(f1ToF4[i], KEYMOD_SHIFT, false, false));
            assertEquals("\033[1;5" + ss3Finals[i], KeyHandler.getCode(f1ToF4[i], KEYMOD_CTRL, true, true));
            assertEquals(
                "\033[1;8" + ss3Finals[i],
                KeyHandler.getCode(f1ToF4[i], KEYMOD_SHIFT | KEYMOD_ALT | KEYMOD_CTRL, false, false)
            );
        }

        // F5-F12: CSI <num>~ unmodified, CSI <num>;<mod>~ when modified.
        int[] f5ToF12 = {
            KeyEvent.KEYCODE_F5,
            KeyEvent.KEYCODE_F6,
            KeyEvent.KEYCODE_F7,
            KeyEvent.KEYCODE_F8,
            KeyEvent.KEYCODE_F9,
            KeyEvent.KEYCODE_F10,
            KeyEvent.KEYCODE_F11,
            KeyEvent.KEYCODE_F12,
        };
        String[] csiNums = {"15", "17", "18", "19", "20", "21", "23", "24"};
        for (int i = 0; i < f5ToF12.length; i++) {
            assertEquals("\033[" + csiNums[i] + "~", KeyHandler.getCode(f5ToF12[i], 0, false, false));
            assertEquals("\033[" + csiNums[i] + ";2~", KeyHandler.getCode(f5ToF12[i], KEYMOD_SHIFT, false, false));
            assertEquals("\033[" + csiNums[i] + ";3~", KeyHandler.getCode(f5ToF12[i], KEYMOD_ALT, false, false));
            assertEquals("\033[" + csiNums[i] + ";5~", KeyHandler.getCode(f5ToF12[i], KEYMOD_CTRL, false, false));
        }

        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_SYSRQ, 0, false, false));
        assertEquals("\033[34~", KeyHandler.getCode(KeyEvent.KEYCODE_BREAK, 0, false, false));
    }

    @Test
    public void navigationEditingAndControlKeys_mapExpectedSequences() {
        assertEquals("\r", KeyHandler.getCode(KeyEvent.KEYCODE_DPAD_CENTER, 0, false, false));
        assertEquals("\033", KeyHandler.getCode(KeyEvent.KEYCODE_ESCAPE, 0, false, false));
        assertEquals("\033", KeyHandler.getCode(KeyEvent.KEYCODE_BACK, 0, false, false));
        assertEquals("\033\033", KeyHandler.getCode(KeyEvent.KEYCODE_ESCAPE, KEYMOD_ALT, false, false));

        assertEquals("\033[2~", KeyHandler.getCode(KeyEvent.KEYCODE_INSERT, 0, false, false));
        assertEquals("\033[2;5~", KeyHandler.getCode(KeyEvent.KEYCODE_INSERT, KEYMOD_CTRL, false, false));
        assertEquals("\033[3~", KeyHandler.getCode(KeyEvent.KEYCODE_FORWARD_DEL, 0, false, false));
        assertEquals("\033[3;2~", KeyHandler.getCode(KeyEvent.KEYCODE_FORWARD_DEL, KEYMOD_SHIFT, false, false));
        assertEquals("\033[5~", KeyHandler.getCode(KeyEvent.KEYCODE_PAGE_UP, 0, false, false));
        assertEquals("\033[6~", KeyHandler.getCode(KeyEvent.KEYCODE_PAGE_DOWN, 0, false, false));

        // Backspace (KEYCODE_DEL): Ctrl switches DEL (0x7F) to BS (0x08); Alt prefixes ESC.
        assertEquals("\u007F", KeyHandler.getCode(KeyEvent.KEYCODE_DEL, 0, false, false));
        assertEquals("\u0008", KeyHandler.getCode(KeyEvent.KEYCODE_DEL, KEYMOD_CTRL, false, false));
        assertEquals("\033\u007F", KeyHandler.getCode(KeyEvent.KEYCODE_DEL, KEYMOD_ALT, false, false));
        assertEquals("\033\u0008", KeyHandler.getCode(KeyEvent.KEYCODE_DEL, KEYMOD_ALT | KEYMOD_CTRL, false, false));

        // Tab & Shift-Tab (back-tab).
        assertEquals("\t", KeyHandler.getCode(KeyEvent.KEYCODE_TAB, 0, false, false));
        assertEquals("\033[Z", KeyHandler.getCode(KeyEvent.KEYCODE_TAB, KEYMOD_SHIFT, false, false));
        assertEquals("\033\t", KeyHandler.getCode(KeyEvent.KEYCODE_TAB, KEYMOD_ALT, false, false));

        // Enter & Alt-Enter.
        assertEquals("\r", KeyHandler.getCode(KeyEvent.KEYCODE_ENTER, 0, false, false));
        assertEquals("\033\r", KeyHandler.getCode(KeyEvent.KEYCODE_ENTER, KEYMOD_ALT, false, false));

        // Space: null unless Ctrl is down (Ctrl+Space -> NUL).
        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_SPACE, 0, false, false));
        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_SPACE, KEYMOD_SHIFT, false, false));
        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_SPACE, KEYMOD_ALT, false, false));
        assertEquals("\0", KeyHandler.getCode(KeyEvent.KEYCODE_SPACE, KEYMOD_CTRL, false, false));
        assertEquals("\033\0", KeyHandler.getCode(KeyEvent.KEYCODE_SPACE, KEYMOD_CTRL | KEYMOD_ALT, false, false));

        // Num Lock only switches the keypad here; SS3 P would be F1.
        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_NUM_LOCK, 0, false, false));
        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_NUM_LOCK, 0, false, true));

        // Regular letter or unknown keycodes return null so normal Unicode input handles them.
        assertNull(KeyHandler.getCode(KeyEvent.KEYCODE_A, 0, false, false));
        assertNull(KeyHandler.getCode(0, 0, false, false));
        assertNull(KeyHandler.getCode(-1, 0, false, false));
    }

    @Test
    public void numpadKeys_respectNumLockKeypadApplicationAndCursorAppModes() {
        // Non-digit numpad operators.
        assertEquals("\r", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, 0, false, false));
        assertEquals("\033\r", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, KEYMOD_ALT, false, false));
        assertEquals("\033OM", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, 0, false, true));
        assertEquals("\033O2M", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, KEYMOD_SHIFT, false, true));
        assertEquals("*", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 0, false, false));
        assertEquals("\033Oj", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 0, false, true));
        assertEquals("+", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ADD, 0, false, false));
        assertEquals("\033Ok", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ADD, 0, false, true));
        assertEquals(",", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_COMMA, 0, false, false));
        assertEquals(",", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_COMMA, 0, false, true));
        assertEquals("-", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 0, false, false));
        assertEquals("\033Om", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 0, false, true));
        assertEquals("/", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 0, false, false));
        assertEquals("\033Oo", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 0, false, true));
        assertEquals("=", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_EQUALS, 0, false, false));
        assertEquals("\033OX", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_EQUALS, 0, false, true));

        // NUMPAD_DOT: Delete when NumLock off; '.' or SS3 n when NumLock on.
        assertEquals("\033[3~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DOT, 0, false, false));
        assertEquals("\033[3;5~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DOT, KEYMOD_CTRL, false, false));
        assertEquals(".", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DOT, KEYMOD_NUM_LOCK, false, false));
        assertEquals(".", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DOT, KEYMOD_NUM_LOCK, false, true));

        // NUMPAD_0..9 with NumLock ON: digits, also in application keypad mode.
        int[] digits = {
            KeyEvent.KEYCODE_NUMPAD_0,
            KeyEvent.KEYCODE_NUMPAD_1,
            KeyEvent.KEYCODE_NUMPAD_2,
            KeyEvent.KEYCODE_NUMPAD_3,
            KeyEvent.KEYCODE_NUMPAD_4,
            KeyEvent.KEYCODE_NUMPAD_5,
            KeyEvent.KEYCODE_NUMPAD_6,
            KeyEvent.KEYCODE_NUMPAD_7,
            KeyEvent.KEYCODE_NUMPAD_8,
            KeyEvent.KEYCODE_NUMPAD_9,
        };
        for (int d = 0; d <= 9; d++) {
            assertEquals(String.valueOf(d), KeyHandler.getCode(digits[d], KEYMOD_NUM_LOCK, false, false));
            assertEquals(String.valueOf(d), KeyHandler.getCode(digits[d], KEYMOD_NUM_LOCK, false, true));
        }

        // NUMPAD_0..9 with NumLock OFF act as navigation/editing keys (except 5 -> '5' / SS3 u).
        assertEquals("\033[2~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_0, 0, false, false));
        assertEquals("\033[2;2~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_0, KEYMOD_SHIFT, false, false));
        assertEquals("\033[F", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_1, 0, false, false));
        assertEquals("\033OF", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_1, 0, true, false));
        assertEquals("\033[1;5F", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_1, KEYMOD_CTRL, false, false));
        assertEquals("\033[B", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_2, 0, false, false));
        assertEquals("\033OB", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_2, 0, true, false));
        assertEquals("\033[6~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_3, 0, false, false));
        assertEquals("\033[D", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_4, 0, false, false));
        assertEquals("\033OD", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_4, 0, true, false));
        assertEquals("5", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_5, 0, false, false));
        assertEquals("\033Ou", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_5, 0, false, true));
        assertEquals("\033[C", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_6, 0, false, false));
        assertEquals("\033OC", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_6, 0, true, false));
        assertEquals("\033[H", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_7, 0, false, false));
        assertEquals("\033OH", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_7, 0, true, false));
        assertEquals("\033[A", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_8, 0, false, false));
        assertEquals("\033OA", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_8, 0, true, false));
        assertEquals("\033[5~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_9, 0, false, false));
    }

    @Test
    public void pageKeys_carryModifiers() {
        int[][] upAndDown = {
            {KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN},
            {KeyEvent.KEYCODE_NUMPAD_9, KeyEvent.KEYCODE_NUMPAD_3},
        };
        for (int[] keys : upAndDown) {
            assertEquals("\033[5;5~", KeyHandler.getCode(keys[0], KEYMOD_CTRL, false, false));
            assertEquals("\033[5;3~", KeyHandler.getCode(keys[0], KEYMOD_ALT, false, false));
            assertEquals("\033[6;5~", KeyHandler.getCode(keys[1], KEYMOD_CTRL, false, false));
            assertEquals("\033[6;3~", KeyHandler.getCode(keys[1], KEYMOD_ALT, false, false));
        }
    }

    @Test
    public void applicationKeypadKeys_carryModifiersWithoutSemicolon() {
        assertEquals("\033O5k", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ADD, KEYMOD_CTRL, false, true));
        assertEquals("\033O3M", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, KEYMOD_ALT, false, true));
        assertEquals("\033O5m", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, KEYMOD_CTRL, false, true));
        assertEquals("\033O2o", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DIVIDE, KEYMOD_SHIFT, false, true));
    }

    @Test
    public void numLock_overridesTheApplicationKeypad() {
        // As in xterm: zsh's smkx and vim enable the application keypad, Num Lock still types.
        assertEquals("9", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_9, KEYMOD_NUM_LOCK | KEYMOD_CTRL, false, true));
        assertEquals("+", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ADD, KEYMOD_NUM_LOCK, false, true));
        assertEquals("*", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, KEYMOD_NUM_LOCK, false, true));
        assertEquals("=", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_EQUALS, KEYMOD_NUM_LOCK, false, true));
        assertEquals("\r", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_ENTER, KEYMOD_NUM_LOCK, false, true));
        assertEquals("\033[3~", KeyHandler.getCode(KeyEvent.KEYCODE_NUMPAD_DOT, 0, false, true));
    }

    @Test
    public void getCodeFromTermcap_coversMappedEntriesAndUnknown() {
        assertNull(KeyHandler.getCodeFromTermcap(null, false, false));
        assertNull(KeyHandler.getCodeFromTermcap("nonexistent", false, false));

        // Arrows normal & application cursor mode.
        assertEquals("\033[A", KeyHandler.getCodeFromTermcap("ku", false, false));
        assertEquals("\033OA", KeyHandler.getCodeFromTermcap("ku", true, false));
        assertEquals("\033[B", KeyHandler.getCodeFromTermcap("kd", false, false));
        assertEquals("\033OB", KeyHandler.getCodeFromTermcap("kd", true, false));
        assertEquals("\033[D", KeyHandler.getCodeFromTermcap("kl", false, false));
        assertEquals("\033OD", KeyHandler.getCodeFromTermcap("kl", true, false));
        assertEquals("\033[C", KeyHandler.getCodeFromTermcap("kr", false, false));
        assertEquals("\033OC", KeyHandler.getCodeFromTermcap("kr", true, false));

        // Shifted navigation & home/end.
        assertEquals("\033[1;2C", KeyHandler.getCodeFromTermcap("%i", false, false));
        assertEquals("\033[1;2H", KeyHandler.getCodeFromTermcap("#2", false, false));
        assertEquals("\033[1;2D", KeyHandler.getCodeFromTermcap("#4", false, false));
        assertEquals("\033[1;2F", KeyHandler.getCodeFromTermcap("*7", false, false));
        assertEquals("\033[1;2B", KeyHandler.getCodeFromTermcap("kDN", false, false));
        assertEquals("\033[1;2B", KeyHandler.getCodeFromTermcap("kF", false, false));
        assertEquals("\033[1;2A", KeyHandler.getCodeFromTermcap("kR", false, false));
        assertEquals("\033[1;2A", KeyHandler.getCodeFromTermcap("kUP", false, false));

        // Home, End, PageUp, PageDown, Keypad K1/K3/K4/K5.
        assertEquals("\033[H", KeyHandler.getCodeFromTermcap("kh", false, false));
        assertEquals("\033OH", KeyHandler.getCodeFromTermcap("K1", true, false));
        assertEquals("\033[F", KeyHandler.getCodeFromTermcap("@7", false, false));
        assertEquals("\033OF", KeyHandler.getCodeFromTermcap("K4", true, false));
        assertEquals("\033[5~", KeyHandler.getCodeFromTermcap("K3", false, false));
        assertEquals("\033[5~", KeyHandler.getCodeFromTermcap("kP", false, false));
        assertEquals("\033[6~", KeyHandler.getCodeFromTermcap("K5", false, false));
        assertEquals("\033[6~", KeyHandler.getCodeFromTermcap("kN", false, false));

        // Editing, back-tab, and keypad enter.
        assertEquals("\u007F", KeyHandler.getCodeFromTermcap("kb", false, false));
        assertEquals("\033[Z", KeyHandler.getCodeFromTermcap("kB", false, false));
        assertEquals("\033[3~", KeyHandler.getCodeFromTermcap("kD", false, false));
        assertEquals("\033[2~", KeyHandler.getCodeFromTermcap("kI", false, false));
        assertEquals("\r", KeyHandler.getCodeFromTermcap("@8", false, false));
        assertEquals("\033OM", KeyHandler.getCodeFromTermcap("@8", false, true));

        // Function keys F1-F12 and shifted F1-F12 (F3-FE).
        assertEquals("\033OP", KeyHandler.getCodeFromTermcap("k1", false, false));
        assertEquals("\033OS", KeyHandler.getCodeFromTermcap("k4", false, false));
        assertEquals("\033[15~", KeyHandler.getCodeFromTermcap("k5", false, false));
        assertEquals("\033[21~", KeyHandler.getCodeFromTermcap("k;", false, false));
        assertEquals("\033[23~", KeyHandler.getCodeFromTermcap("F1", false, false));
        assertEquals("\033[24~", KeyHandler.getCodeFromTermcap("F2", false, false));
        assertEquals("\033[1;2P", KeyHandler.getCodeFromTermcap("F3", false, false));
        assertEquals("\033[1;2S", KeyHandler.getCodeFromTermcap("F6", false, false));
        assertEquals("\033[15;2~", KeyHandler.getCodeFromTermcap("F7", false, false));
        assertEquals("\033[24;2~", KeyHandler.getCodeFromTermcap("FE", false, false));
    }
}
