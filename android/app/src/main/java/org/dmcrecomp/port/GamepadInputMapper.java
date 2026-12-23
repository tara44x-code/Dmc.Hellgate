package org.dmcrecomp.port;

import android.os.Build;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.Locale;

/**
 * Translates Android physical Bluetooth/USB gamepads (Xbox, DualSense, DualShock,
 * Gamesir, Backbone, 8BitDo, Switch Pro, generic D-Input HID controllers) into
 * Win32 XINPUT_STATE bitmasks and axes for xinput_hle.c.
 */
public class GamepadInputMapper {
    private static final String TAG = "DmCGamepad";

    /* Standard Win32 XINPUT_GAMEPAD_* button masks */
    public static final int XINPUT_DPAD_UP        = 0x0001;
    public static final int XINPUT_DPAD_DOWN      = 0x0002;
    public static final int XINPUT_DPAD_LEFT      = 0x0004;
    public static final int XINPUT_DPAD_RIGHT     = 0x0008;
    public static final int XINPUT_START          = 0x0010;
    public static final int XINPUT_BACK           = 0x0020;
    public static final int XINPUT_LEFT_THUMB     = 0x0040;
    public static final int XINPUT_RIGHT_THUMB    = 0x0080;
    public static final int XINPUT_LEFT_SHOULDER  = 0x0100;
    public static final int XINPUT_RIGHT_SHOULDER = 0x0200;
    public static final int XINPUT_A              = 0x1000;
    public static final int XINPUT_B              = 0x2000;
    public static final int XINPUT_X              = 0x4000;
    public static final int XINPUT_Y              = 0x8000;

    private static final float STICK_DEADZONE = 0.12f;

    private int buttonsMask;
    private int leftTrigger;
    private int rightTrigger;
    private int thumbLX;
    private int thumbLY;
    private int thumbRX;
    private int thumbRY;
    private boolean physicalConnected;
    private String connectedDeviceName = "";

    public interface OnPhysicalStateListener {
        void onPhysicalGamepadActiveChanged(boolean active);
    }

    private OnPhysicalStateListener listener;

    public void setListener(OnPhysicalStateListener listener) {
        this.listener = listener;
    }

    public boolean isPhysicalConnected() {
        return physicalConnected;
    }

    public String getConnectedDeviceName() {
        return connectedDeviceName;
    }

    private static boolean isBlockedBuiltinDevice(InputDevice dev) {
        if (dev == null) return false;
        String name = dev.getName();
        if (name == null) return false;
        String low = name.toLowerCase(Locale.US);
        return low.contains("fpc") || low.contains("fingerprint") || low.contains("goodix")
                || low.contains("silead") || low.contains("focaltech")
                || low.contains("xiaomi-touch") || low.contains("touchpad")
                || low.contains("touchscreen") || low.contains("touch_screen")
                || low.contains("mtk-tpd") || low.contains("fts_ts")
                || low.contains("synaptics") || low.contains("atmel") || low.contains("elan")
                || low.contains("gpio-keys") || low.contains("qpnp_pon")
                || low.contains("pwrkey") || low.contains("hall")
                || low.contains("snd-card") || low.contains("button jack")
                || low.contains("headset") || low.contains("haptic")
                || low.contains("vibrator");
    }

    public static boolean isGamepadDevice(InputDevice dev) {
        if (dev == null) return false;
        int sources = dev.getSources();
        boolean hasGamepad     = (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        boolean hasJoystick    = (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        boolean hasTouchscreen = (sources & InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN;
        boolean isExternal     = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) && dev.isExternal();

        /* Ignore touchscreens, virtual system nodes, and built-in kernel sensor / audio-jack
         * devices (e.g. POCO/Xiaomi uinput-fpc reports SOURCE_GAMEPAD, while Qualcomm
         * "kona-mtp-snd-card Button Jack" and "xiaomi-touch" expose BTN_0..5 via Generic.kl). */
        if (hasTouchscreen && !(hasGamepad && hasJoystick)) return false;
        if (isBlockedBuiltinDevice(dev)) return false;
        if (dev.isVirtual() && !(hasGamepad && hasJoystick)) return false;

        /* Never auto-classify built-in SOURCE_KEYBOARD-only nodes as gamepads; only allow
         * external BT/USB devices without GAMEPAD/JOYSTICK flags if they have real A+B keys. */
        if (!hasGamepad && !hasJoystick) {
            if (!isExternal) return false;
            boolean[] ab = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B);
            return ab != null && ab.length >= 2 && ab[0] && ab[1];
        }

        /* Accept standard Android gamepad keys, generic HID BUTTON_1+BUTTON_2, or analog X/Y stick */
        boolean[] keys = dev.hasKeys(
                KeyEvent.KEYCODE_BUTTON_A,
                KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X,
                KeyEvent.KEYCODE_BUTTON_Y,
                KeyEvent.KEYCODE_BUTTON_L1,
                KeyEvent.KEYCODE_BUTTON_R1,
                KeyEvent.KEYCODE_BUTTON_START);
        if (keys != null) {
            for (boolean k : keys) {
                if (k) return true;
            }
        }
        boolean[] hid = dev.hasKeys(KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_2);
        if (hid != null && hid.length >= 2 && hid[0] && hid[1]) {
            return true;
        }
        return hasJoystick
                && dev.getMotionRange(MotionEvent.AXIS_X) != null
                && dev.getMotionRange(MotionEvent.AXIS_Y) != null;
    }

    public boolean detectConnectedGamepads() {
        boolean found = false;
        String foundName = "";
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (isGamepadDevice(dev)) {
                found = true;
                foundName = (dev.getName() != null) ? dev.getName().trim() : "";
                boolean ext = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) && dev.isExternal();
                Log.i(TAG, "Physical gamepad detected: id=" + id
                        + " name='" + foundName + "' sources=0x" + Integer.toHexString(dev.getSources())
                        + " external=" + ext);
                break;
            }
        }
        connectedDeviceName = foundName;
        if (!found) {
            /* Clear any held buttons/axes if the controller was disconnected mid-game. */
            if (buttonsMask != 0 || leftTrigger != 0 || rightTrigger != 0
                    || thumbLX != 0 || thumbLY != 0 || thumbRX != 0 || thumbRY != 0) {
                buttonsMask = 0;
                leftTrigger = 0;
                rightTrigger = 0;
                thumbLX = 0;
                thumbLY = 0;
                thumbRX = 0;
                thumbRY = 0;
                NativeEngineBridge.nativeUpdateXInput(0, 0, 0, 0, 0, 0, 0, false);
            }
        }
        setPhysicalActive(found);
        return found;
    }

    public boolean onKeyEvent(KeyEvent event) {
        InputDevice dev = event.getDevice();
        if (isBlockedBuiltinDevice(dev)) {
            return false;
        }
        if (!isGamepadDevice(dev)) {
            /* Fallback: accept explicit gamepad keycodes from external/unclassified controllers,
             * but never from built-in non-gamepad kernel nodes (headset jack BTN_1..5 etc.). */
            if (!KeyEvent.isGamepadButton(event.getKeyCode())) {
                return false;
            }
            if (dev != null) {
                int src = dev.getSources();
                boolean hasPadOrJoy = ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD)
                        || ((src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK);
                boolean ext = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) && dev.isExternal();
                if (!hasPadOrJoy && !ext) {
                    return false;
                }
            }
        }
        int kc = event.getKeyCode();
        int bit = mapKeyCodeToXInput(kc);
        if (bit == 0) {
            if (kc == KeyEvent.KEYCODE_BUTTON_L2 || kc == KeyEvent.KEYCODE_BUTTON_7) {
                leftTrigger = (event.getAction() == KeyEvent.ACTION_DOWN) ? 255 : 0;
                updateDeviceNameIfEmpty(dev);
                setPhysicalActive(true);
                pushState();
                return true;
            }
            if (kc == KeyEvent.KEYCODE_BUTTON_R2 || kc == KeyEvent.KEYCODE_BUTTON_8) {
                rightTrigger = (event.getAction() == KeyEvent.ACTION_DOWN) ? 255 : 0;
                updateDeviceNameIfEmpty(dev);
                setPhysicalActive(true);
                pushState();
                return true;
            }
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            buttonsMask |= bit;
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            buttonsMask &= ~bit;
        }
        updateDeviceNameIfEmpty(dev);
        setPhysicalActive(true);
        pushState();
        return true;
    }

    public boolean onGenericMotionEvent(MotionEvent event) {
        InputDevice dev = event.getDevice();
        if (isBlockedBuiltinDevice(dev)) {
            return false;
        }
        boolean isJoyEvent = (event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (event.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        if ((!isGamepadDevice(dev) && !isJoyEvent) || event.getAction() != MotionEvent.ACTION_MOVE) {
            return false;
        }
        updateDeviceNameIfEmpty(dev);
        setPhysicalActive(true);

        float lx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X));
        float ly = applyDeadzone(-event.getAxisValue(MotionEvent.AXIS_Y)); /* XInput +Y is up */

        /* Support both standard (AXIS_Z/AXIS_RZ) and alternate HID (AXIS_RX/AXIS_RY) right sticks */
        float rawRx = pickRightAxis(dev, event, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX);
        float rawRy = pickRightAxis(dev, event, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY);
        float rx = applyDeadzone(rawRx);
        float ry = applyDeadzone(-rawRy);

        thumbLX = floatToStick(lx);
        thumbLY = floatToStick(ly);
        thumbRX = floatToStick(rx);
        thumbRY = floatToStick(ry);

        /* Only overwrite triggers from motion axes if the device actually exposes analog trigger
         * axes; otherwise digital L2/R2 KeyEvents stay intact while moving sticks. */
        boolean hasAnalogLT = (dev == null)
                || dev.getMotionRange(MotionEvent.AXIS_LTRIGGER, event.getSource()) != null
                || dev.getMotionRange(MotionEvent.AXIS_BRAKE, event.getSource()) != null;
        boolean hasAnalogRT = (dev == null)
                || dev.getMotionRange(MotionEvent.AXIS_RTRIGGER, event.getSource()) != null
                || dev.getMotionRange(MotionEvent.AXIS_GAS, event.getSource()) != null;
        if (hasAnalogLT) {
            float lt = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                                event.getAxisValue(MotionEvent.AXIS_BRAKE));
            leftTrigger = Math.max(0, Math.min(255, Math.round(lt * 255.0f)));
        }
        if (hasAnalogRT) {
            float rt = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                                event.getAxisValue(MotionEvent.AXIS_GAS));
            rightTrigger = Math.max(0, Math.min(255, Math.round(rt * 255.0f)));
        }

        boolean hasHat = (dev == null)
                || dev.getMotionRange(MotionEvent.AXIS_HAT_X, event.getSource()) != null
                || dev.getMotionRange(MotionEvent.AXIS_HAT_Y, event.getSource()) != null;
        if (hasHat) {
            float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
            buttonsMask &= ~(XINPUT_DPAD_LEFT | XINPUT_DPAD_RIGHT | XINPUT_DPAD_UP | XINPUT_DPAD_DOWN);
            if (hatX < -0.5f) buttonsMask |= XINPUT_DPAD_LEFT;
            if (hatX >  0.5f) buttonsMask |= XINPUT_DPAD_RIGHT;
            if (hatY < -0.5f) buttonsMask |= XINPUT_DPAD_UP;
            if (hatY >  0.5f) buttonsMask |= XINPUT_DPAD_DOWN;
        }

        pushState();
        return true;
    }

    private static float pickRightAxis(InputDevice dev, MotionEvent event, int primaryAxis, int altAxis) {
        float primary = event.getAxisValue(primaryAxis);
        float alt     = event.getAxisValue(altAxis);
        if (dev != null) {
            boolean hasPrimary = dev.getMotionRange(primaryAxis, event.getSource()) != null;
            boolean hasAlt     = dev.getMotionRange(altAxis, event.getSource()) != null;
            if (!hasPrimary && hasAlt) return alt;
            if (hasPrimary && !hasAlt) return primary;
        }
        return (Math.abs(primary) >= Math.abs(alt)) ? primary : alt;
    }

    private void updateDeviceNameIfEmpty(InputDevice dev) {
        if ((connectedDeviceName == null || connectedDeviceName.isEmpty()) && dev != null && dev.getName() != null) {
            connectedDeviceName = dev.getName().trim();
        }
    }

    private void setPhysicalActive(boolean active) {
        if (physicalConnected != active) {
            physicalConnected = active;
            if (listener != null) {
                listener.onPhysicalGamepadActiveChanged(active);
            }
        }
    }

    private void pushState() {
        NativeEngineBridge.nativeUpdateXInput(
                buttonsMask, leftTrigger, rightTrigger,
                thumbLX, thumbLY, thumbRX, thumbRY,
                true);
    }

    private static float applyDeadzone(float v) {
        if (Math.abs(v) < STICK_DEADZONE) return 0.0f;
        float sign = Math.signum(v);
        float norm = (Math.abs(v) - STICK_DEADZONE) / (1.0f - STICK_DEADZONE);
        return sign * Math.min(1.0f, norm);
    }

    private static int floatToStick(float v) {
        int val = Math.round(v * 32767.0f);
        if (val > 32767) return 32767;
        if (val < -32768) return -32768;
        return val;
    }

    private static int mapKeyCodeToXInput(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_1:      return XINPUT_A;
            case KeyEvent.KEYCODE_BUTTON_B:
            case KeyEvent.KEYCODE_BUTTON_2:      return XINPUT_B;
            case KeyEvent.KEYCODE_BUTTON_X:
            case KeyEvent.KEYCODE_BUTTON_3:      return XINPUT_X;
            case KeyEvent.KEYCODE_BUTTON_Y:
            case KeyEvent.KEYCODE_BUTTON_4:      return XINPUT_Y;
            case KeyEvent.KEYCODE_BUTTON_L1:
            case KeyEvent.KEYCODE_BUTTON_5:      return XINPUT_LEFT_SHOULDER;
            case KeyEvent.KEYCODE_BUTTON_R1:
            case KeyEvent.KEYCODE_BUTTON_6:      return XINPUT_RIGHT_SHOULDER;
            case KeyEvent.KEYCODE_BUTTON_THUMBL:
            case KeyEvent.KEYCODE_BUTTON_11:     return XINPUT_LEFT_THUMB;
            case KeyEvent.KEYCODE_BUTTON_THUMBR:
            case KeyEvent.KEYCODE_BUTTON_12:     return XINPUT_RIGHT_THUMB;
            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_BUTTON_10:     return XINPUT_START;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
            case KeyEvent.KEYCODE_BUTTON_9:      return XINPUT_BACK;
            case KeyEvent.KEYCODE_DPAD_UP:       return XINPUT_DPAD_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN:     return XINPUT_DPAD_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT:     return XINPUT_DPAD_LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT:    return XINPUT_DPAD_RIGHT;
            default:                             return 0;
        }
    }
}
