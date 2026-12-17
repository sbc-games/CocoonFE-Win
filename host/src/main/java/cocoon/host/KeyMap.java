package cocoon.host;

import static java.awt.event.KeyEvent.*;

import android.view.KeyEvent;

/** Windows (AWT) key codes to Android key codes. Escape acts as Android's Back key. */
final class KeyMap {
    private KeyMap() {}

    static int toAndroid(int vk) {
        if (vk >= VK_A && vk <= VK_Z) return KeyEvent.KEYCODE_A + (vk - VK_A);
        if (vk >= VK_0 && vk <= VK_9) return KeyEvent.KEYCODE_0 + (vk - VK_0);
        if (vk >= VK_NUMPAD0 && vk <= VK_NUMPAD9) return KeyEvent.KEYCODE_NUMPAD_0 + (vk - VK_NUMPAD0);
        if (vk >= VK_F1 && vk <= VK_F12) return KeyEvent.KEYCODE_F1 + (vk - VK_F1);
        return switch (vk) {
            case VK_ESCAPE -> KeyEvent.KEYCODE_BACK;
            case VK_UP -> KeyEvent.KEYCODE_DPAD_UP;
            case VK_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN;
            case VK_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT;
            case VK_RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT;
            case VK_ENTER -> KeyEvent.KEYCODE_ENTER;
            case VK_SPACE -> KeyEvent.KEYCODE_SPACE;
            case VK_TAB -> KeyEvent.KEYCODE_TAB;
            case VK_BACK_SPACE -> KeyEvent.KEYCODE_DEL;
            case VK_DELETE -> KeyEvent.KEYCODE_FORWARD_DEL;
            case VK_HOME -> KeyEvent.KEYCODE_MOVE_HOME;
            case VK_END -> KeyEvent.KEYCODE_MOVE_END;
            case VK_PAGE_UP -> KeyEvent.KEYCODE_PAGE_UP;
            case VK_PAGE_DOWN -> KeyEvent.KEYCODE_PAGE_DOWN;
            case VK_SHIFT -> KeyEvent.KEYCODE_SHIFT_LEFT;
            case VK_CONTROL -> KeyEvent.KEYCODE_CTRL_LEFT;
            case VK_ALT -> KeyEvent.KEYCODE_ALT_LEFT;
            case VK_COMMA -> KeyEvent.KEYCODE_COMMA;
            case VK_PERIOD -> KeyEvent.KEYCODE_PERIOD;
            case VK_MINUS -> KeyEvent.KEYCODE_MINUS;
            case VK_EQUALS -> KeyEvent.KEYCODE_EQUALS;
            case VK_SLASH -> KeyEvent.KEYCODE_SLASH;
            case VK_BACK_SLASH -> KeyEvent.KEYCODE_BACKSLASH;
            case VK_SEMICOLON -> KeyEvent.KEYCODE_SEMICOLON;
            case VK_QUOTE -> KeyEvent.KEYCODE_APOSTROPHE;
            case VK_OPEN_BRACKET -> KeyEvent.KEYCODE_LEFT_BRACKET;
            case VK_CLOSE_BRACKET -> KeyEvent.KEYCODE_RIGHT_BRACKET;
            case VK_BACK_QUOTE -> KeyEvent.KEYCODE_GRAVE;
            default -> KeyEvent.KEYCODE_UNKNOWN;
        };
    }

    static int meta(int awtModifiersEx) {
        int m = 0;
        if ((awtModifiersEx & java.awt.event.InputEvent.SHIFT_DOWN_MASK) != 0) m |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        if ((awtModifiersEx & java.awt.event.InputEvent.CTRL_DOWN_MASK) != 0) m |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        if ((awtModifiersEx & java.awt.event.InputEvent.ALT_DOWN_MASK) != 0) m |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        return m;
    }
}
