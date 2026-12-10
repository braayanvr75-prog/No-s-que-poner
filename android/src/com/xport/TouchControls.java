package com.xport;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

// on-screen Xbox 360 pad drawn over the game (no physical pad needed). Every change is
// sent to the runtime as one pad state (MainActivity.nativeSetPad -> os::touch_pad ->
// XamInputGetState / XamInputGetKeystrokeEx in runtime/kernel/xam.cpp).
//   - Left half: floating left stick (move, steer); its centre is where the finger lands.
//   - Right half: touch camera. Dragging a finger anywhere on the right half turns the view (like
//     a phone shooter): the faster the drag, the faster the turn; lifting the finger stops it. It
//     is sent to the game as the right stick, so nothing else needs to know. No fixed stick circle.
//   - Buttons: A B X Y bottom right, RT/LT above them (both on the right, so braking works while
//     steering with the left thumb), LB/RB and L3/R3 at the top corners, the d-pad on the left
//     (the phone is d-pad up), BACK and START at the top centre.
// A finger that lands on a button keeps it pressed until it is lifted.
public class TouchControls extends View {
    // XAMINPUT_GAMEPAD_* bits.
    static final int DPAD_UP = 0x0001, DPAD_DOWN = 0x0002, DPAD_LEFT = 0x0004, DPAD_RIGHT = 0x0008;
    static final int START = 0x0010, BACK = 0x0020, LEFT_THUMB = 0x0040, RIGHT_THUMB = 0x0080;
    static final int LEFT_SHOULDER = 0x0100, RIGHT_SHOULDER = 0x0200;
    static final int A = 0x1000, B = 0x2000, X = 0x4000, Y = 0x8000;
    // Pseudo-bits for the triggers (sent as 255 in the trigger values, not as buttons).
    static final int LEFT_TRIGGER = 0x10000, RIGHT_TRIGGER = 0x20000;
    // Pseudo-bit of the BUG button (never sent to the game): it hides the controls and saves the
    // frame for tools/xbug; the next touch shows the controls again.
    static final int BUG = 0x40000;
    // Pseudo-bit of the RES button (never sent to the game): it cycles the saved resolution.
    static final int RES = 0x80000;
    // Pseudo-bit of the GFX button (never sent to the game): it cycles the saved graphics level.
    static final int GFX = 0x100000;
    // Pseudo-bit of the SHD button (never sent to the game): it switches the shadows on or off.
    static final int SHD = 0x200000;
    // Pseudo-bit of the EDIT button (never sent to the game): it opens the layout editor.
    static final int EDIT = 0x400000;
    // Pseudo-bit of the AIM button (never sent to the game): it cycles the aim help level.
    static final int AIM = 0x800000;
    private static final String PREFS = "xport_settings";
    // The left stick's resting place (fractions of the view) and radius (dp).
    private static final float STICK_FX = 0.17f, STICK_FY = 0.72f, STICK_RADIUS_DP = 64;
    private static final float MIN_SIZE = 0.5f, MAX_SIZE = 2.0f;
    // Aim help: how much slower the camera turns while LT or RT is held (aim and fire).
    private static final float[] AIM_SLOW = {1f, 0.75f, 0.55f, 0.4f};
    private static final String[] AIM_LABELS = {"AIM0", "AIM1", "AIM2", "AIM3"};
    private static final String[] AIM_NAMES = {"apagada", "leve", "media", "fuerte"};

    interface Listener {
        void onPad(int buttons, int leftTrigger, int rightTrigger, int lx, int ly, int rx, int ry);

        // The RES button was tapped: MainActivity picks the next resolution step.
        void onResolution();

        // The GFX button was tapped: MainActivity picks the next graphics level.
        void onGraphics();

        // The SHD button was tapped: MainActivity switches the saved shadows setting.
        void onShadows();

        // LISTO after BUG: the frame is saved with the taps on what is wrong (x, y pairs in this
        // view's pixels) for tools/xbug's draw locator.
        void onBug(float[] marks, int width, int height);
    }

    private static final class Button {
        String label;
        final int bits;
        float fx, fy;
        final float defaultFx, defaultFy, radiusDp;
        float sizeScale = 1;
        final int color;
        float cx, cy, radius;
        int pointer = -1;

        Button(String label, int bits, float fx, float fy, float radiusDp, int color) {
            this.label = label;
            this.bits = bits;
            this.fx = fx;
            this.fy = fy;
            this.defaultFx = fx;
            this.defaultFy = fy;
            this.radiusDp = radiusDp;
            this.color = color;
        }
    }

    private static final class Stick {
        int pointer = -1;
        float originX, originY, x, y;
        float defaultX, defaultY;
        float radius;
        boolean follow;

        float valueX() {
            return pointer < 0 ? 0 : clamp((x - originX) / radius);
        }

        float valueY() {
            return pointer < 0 ? 0 : clamp((originY - y) / radius);
        }
    }

    private final ArrayList<Button> buttons = new ArrayList<>();
    private Button resButton, gfxButton, shdButton, editButton, aimButton, rtButton, ltButton;
    // Layout editor (EDIT button): drag a button or the left stick to move it, - and + to resize it.
    private boolean editing;
    private Button selectedButton;
    private boolean stickSelected;
    private int editPointer = -1;
    private float dragOffsetX, dragOffsetY;
    private float stickFx = STICK_FX, stickFy = STICK_FY, stickSize = 1;
    private float editPanelY, editPanelRadius;
    private final float[] editPanelX = new float[4];
    private int aimLevel;
    private final Stick leftStick = new Stick();
    // Touch camera (right half). Finger movement is collected between ticks and turned into a
    // right-stick value (-1..1) every CAMERA_TICK_MS while the finger is down.
    private static final long CAMERA_TICK_MS = 16;
    // dp the finger must move in one tick for full stick deflection at sensitivity 1.
    private static final float LOOK_FULL_DP = 6f;
    // Games ignore a stick near the centre; any real drag starts above this, so slow drags still turn.
    private static final float LOOK_DEADZONE = 0.15f;
    // Drag below this (as a fraction of full deflection) counts as finger jitter.
    private static final float LOOK_JITTER = 0.03f;
    // How much of the previous value is kept: smooths the 120 Hz touch events for a 30 fps game.
    private static final float LOOK_SMOOTHING = 0.5f;
    private int cameraPointer = -1;
    private float cameraLastX, cameraLastY, cameraAccX, cameraAccY, cameraDrawX, cameraDrawY;
    private float cameraX, cameraY;
    private long cameraLastTick;
    private float lookSensX = 1.5f, lookSensY = 1.5f;
    private boolean invertY;
    private final Runnable cameraTick = new Runnable() {
        @Override
        public void run() {
            if (cameraPointer < 0) {
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            float elapsed = Math.max(1, now - cameraLastTick);
            cameraLastTick = now;
            // Pixels for full deflection in the time that really passed since the last tick.
            float full = LOOK_FULL_DP * getResources().getDisplayMetrics().density
                    * (elapsed / CAMERA_TICK_MS);
            boolean aiming = (rtButton != null && rtButton.pointer >= 0)
                    || (ltButton != null && ltButton.pointer >= 0);
            float aim = aiming ? AIM_SLOW[aimLevel] : 1f;
            float targetX = lookAxis(cameraAccX / full * lookSensX * aim);
            float targetY = lookAxis(-cameraAccY / full * lookSensY * aim * (invertY ? -1 : 1));
            cameraAccX = 0;
            cameraAccY = 0;
            cameraX = smoothLook(cameraX, targetX);
            cameraY = smoothLook(cameraY, targetY);
            sendState(false);
            postDelayed(this, CAMERA_TICK_MS);
        }
    };
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float density;
    // The launcher's Tamaño de botones (0.85, 1, 1.2) and Vibración.
    private float scale = 1;
    private boolean haptics = true;
    private Listener listener;
    private int lastButtons = -1, lastLX, lastLY, lastRX, lastRY;
    // After BUG: only the LISTO button and the marks are drawn; each tap elsewhere marks where
    // the bug is (onBugMark), LISTO shows the controls again.
    private boolean hidden;
    private boolean ignoreUntilUp;
    private final ArrayList<float[]> marks = new ArrayList<>();
    private float doneX, doneY, doneRadius;
    // setStickRedrawLimit: stick moves redraw at most every this many ms (0 = on every move). Following
    // the finger at the panel's 120 Hz redrew the whole overlay, labels included, four times per
    // 30 fps game frame: ~11% of a core on the UI threads plus GPU time beside the game's (Gears of
    // War 3, POCO, 2026-11-03). Presses, releases and the pad state sent to the game are not
    // delayed.
    private long stickRedrawMs;
    private long lastRedraw;
    private boolean redrawPosted;
    private final Runnable delayedRedraw = new Runnable() {
        @Override
        public void run() {
            redrawPosted = false;
            lastRedraw = android.os.SystemClock.uptimeMillis();
            invalidate();
        }
    };

    public TouchControls(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2 * density);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setColor(Color.argb(200, 255, 255, 255));

        int green = Color.rgb(80, 200, 90), red = Color.rgb(230, 70, 60);
        int blue = Color.rgb(70, 130, 240), yellow = Color.rgb(240, 200, 50);
        int gray = Color.rgb(200, 200, 200);
        // Positions as fractions of the view size, radii in dp.
        buttons.add(new Button("A", A, 0.875f, 0.86f, 30, green));
        buttons.add(new Button("B", B, 0.945f, 0.70f, 30, red));
        buttons.add(new Button("X", X, 0.805f, 0.70f, 30, blue));
        buttons.add(new Button("Y", Y, 0.875f, 0.54f, 30, yellow));
        buttons.add(new Button("RT", RIGHT_TRIGGER, 0.945f, 0.36f, 32, gray));
        buttons.add(new Button("LT", LEFT_TRIGGER, 0.805f, 0.36f, 32, gray));
        buttons.add(new Button("RB", RIGHT_SHOULDER, 0.945f, 0.13f, 26, gray));
        buttons.add(new Button("R3", RIGHT_THUMB, 0.805f, 0.13f, 22, gray));
        buttons.add(new Button("LB", LEFT_SHOULDER, 0.055f, 0.13f, 26, gray));
        buttons.add(new Button("L3", LEFT_THUMB, 0.17f, 0.13f, 22, gray));
        buttons.add(new Button("BACK", BACK, 0.43f, 0.07f, 22, gray));
        buttons.add(new Button("START", START, 0.57f, 0.07f, 22, gray));
        buttons.add(new Button("▲", DPAD_UP, 0.055f, 0.31f, 18, gray));
        buttons.add(new Button("▼", DPAD_DOWN, 0.055f, 0.53f, 18, gray));
        buttons.add(new Button("◀", DPAD_LEFT, 0.020f, 0.42f, 18, gray));
        buttons.add(new Button("▶", DPAD_RIGHT, 0.090f, 0.42f, 18, gray));
        // Resolution button (top left of centre): its label is the saved resolution percent.
        resButton = new Button("100%", RES, 0.335f, 0.07f, 22, Color.rgb(120, 200, 255));
        buttons.add(resButton);
        // Graphics level button (left of RES): its label is the saved level (NORM, MED, BAJO, MIN).
        gfxButton = new Button("NORM", GFX, 0.25f, 0.07f, 22, Color.rgb(255, 170, 90));
        buttons.add(gfxButton);
        // Shadows button (under GFX): SOM+ shadows on, SOM- shadows off (saved for the next start).
        shdButton = new Button("SOM+", SHD, 0.25f, 0.20f, 22, Color.rgb(190, 150, 255));
        buttons.add(shdButton);
        // Aim help button (right of SHD): AIM0 off, AIM1 to AIM3 slow the camera while aiming/firing.
        aimButton = new Button("AIM0", AIM, 0.335f, 0.20f, 22, Color.rgb(140, 255, 160));
        buttons.add(aimButton);
        // Layout editor button (right of AIM).
        editButton = new Button("EDIT", EDIT, 0.42f, 0.20f, 22, Color.rgb(255, 230, 120));
        buttons.add(editButton);
        // The BUG capture (development): not in the published build (BuildMode.RELEASE).
        if (!BuildMode.RELEASE) {
            buttons.add(new Button("BUG", BUG, 0.70f, 0.07f, 18, Color.rgb(255, 60, 160)));
        }
        for (Button button : buttons) {
            if (button.bits == RIGHT_TRIGGER) {
                rtButton = button;
            } else if (button.bits == LEFT_TRIGGER) {
                ltButton = button;
            }
        }
        loadLayout();
    }

    private android.content.SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // The saved positions and sizes of the buttons and the left stick, and the aim help level.
    private void loadLayout() {
        android.content.SharedPreferences prefs = prefs();
        for (Button button : buttons) {
            String key = "lay_" + Integer.toHexString(button.bits);
            if (prefs.contains(key + "_x")) {
                button.fx = Math.max(0.02f, Math.min(0.98f, prefs.getFloat(key + "_x", button.fx)));
                button.fy = Math.max(0.02f, Math.min(0.98f, prefs.getFloat(key + "_y", button.fy)));
                button.sizeScale = Math.max(MIN_SIZE, Math.min(MAX_SIZE, prefs.getFloat(key + "_s", 1)));
            }
        }
        if (prefs.contains("lay_stick_x")) {
            stickFx = Math.max(0.02f, Math.min(0.98f, prefs.getFloat("lay_stick_x", STICK_FX)));
            stickFy = Math.max(0.02f, Math.min(0.98f, prefs.getFloat("lay_stick_y", STICK_FY)));
            stickSize = Math.max(MIN_SIZE, Math.min(MAX_SIZE, prefs.getFloat("lay_stick_s", 1)));
        }
        aimLevel = Math.max(0, Math.min(AIM_SLOW.length - 1, prefs.getInt("aim_level", 0)));
        aimButton.label = AIM_LABELS[aimLevel];
    }

    private void saveLayout() {
        android.content.SharedPreferences.Editor editor = prefs().edit();
        for (Button button : buttons) {
            String key = "lay_" + Integer.toHexString(button.bits);
            editor.putFloat(key + "_x", button.fx);
            editor.putFloat(key + "_y", button.fy);
            editor.putFloat(key + "_s", button.sizeScale);
        }
        editor.putFloat("lay_stick_x", stickFx);
        editor.putFloat("lay_stick_y", stickFy);
        editor.putFloat("lay_stick_s", stickSize);
        editor.apply();
    }

    // Back to the original layout (only the layout keys are removed, not the other settings).
    private void resetLayout() {
        android.content.SharedPreferences.Editor editor = prefs().edit();
        for (Button button : buttons) {
            String key = "lay_" + Integer.toHexString(button.bits);
            editor.remove(key + "_x");
            editor.remove(key + "_y");
            editor.remove(key + "_s");
            button.fx = button.defaultFx;
            button.fy = button.defaultFy;
            button.sizeScale = 1;
        }
        editor.remove("lay_stick_x");
        editor.remove("lay_stick_y");
        editor.remove("lay_stick_s");
        editor.apply();
        stickFx = STICK_FX;
        stickFy = STICK_FY;
        stickSize = 1;
        applyLayout(getWidth(), getHeight());
        invalidate();
    }

    private void applyLayout(int width, int height) {
        for (Button button : buttons) {
            button.cx = button.fx * width;
            button.cy = button.fy * height;
            button.radius = button.radiusDp * density * scale * button.sizeScale;
        }
        leftStick.radius = STICK_RADIUS_DP * density * scale * stickSize;
        leftStick.defaultX = stickFx * width;
        leftStick.defaultY = stickFy * height;
    }

    private void startEditing() {
        for (Button button : buttons) {
            button.pointer = -1;
        }
        leftStick.pointer = -1;
        stopCamera();
        sendState(true);
        editing = true;
        selectedButton = null;
        stickSelected = false;
        editPointer = -1;
        invalidate();
    }

    private void stopEditing() {
        editing = false;
        selectedButton = null;
        stickSelected = false;
        editPointer = -1;
        saveLayout();
        ignoreUntilUp = true;
        invalidate();
    }

    private void cycleAim() {
        aimLevel = (aimLevel + 1) % AIM_SLOW.length;
        aimButton.label = AIM_LABELS[aimLevel];
        prefs().edit().putInt("aim_level", aimLevel).apply();
        android.widget.Toast.makeText(getContext(), "Ayuda de puntería " + AIM_NAMES[aimLevel]
                + (aimLevel > 0 ? ": la cámara gira más lenta al apuntar o disparar" : ""),
                android.widget.Toast.LENGTH_SHORT).show();
        invalidate();
    }

    // The editor's own buttons: 0 -, 1 +, 2 RESET, 3 LISTO; -1 none.
    private int hitEditPanel(float x, float y) {
        for (int i = 0; i < editPanelX.length; ++i) {
            float dx = x - editPanelX[i], dy = y - editPanelY;
            if (dx * dx + dy * dy <= editPanelRadius * editPanelRadius * 1.4f) {
                return i;
            }
        }
        return -1;
    }

    private void resizeSelected(float factor) {
        if (selectedButton != null) {
            selectedButton.sizeScale = Math.max(MIN_SIZE,
                    Math.min(MAX_SIZE, selectedButton.sizeScale * factor));
        } else if (stickSelected) {
            stickSize = Math.max(MIN_SIZE, Math.min(MAX_SIZE, stickSize * factor));
        } else {
            return;
        }
        applyLayout(getWidth(), getHeight());
        saveLayout();
        invalidate();
    }

    private boolean handleEditTouch(MotionEvent event, int action, int index) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (editPointer >= 0) {
                    return true;
                }
                float x = event.getX(index), y = event.getY(index);
                int panel = hitEditPanel(x, y);
                if (panel == 0) {
                    resizeSelected(1 / 1.1f);
                } else if (panel == 1) {
                    resizeSelected(1.1f);
                } else if (panel == 2) {
                    resetLayout();
                } else if (panel == 3) {
                    stopEditing();
                } else {
                    Button button = hitButton(x, y);
                    if (button != null) {
                        selectedButton = button;
                        stickSelected = false;
                        editPointer = event.getPointerId(index);
                        dragOffsetX = x - button.cx;
                        dragOffsetY = y - button.cy;
                    } else {
                        float dx = x - leftStick.defaultX, dy = y - leftStick.defaultY;
                        if (dx * dx + dy * dy <= leftStick.radius * leftStick.radius) {
                            selectedButton = null;
                            stickSelected = true;
                            editPointer = event.getPointerId(index);
                            dragOffsetX = dx;
                            dragOffsetY = dy;
                        }
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (editPointer < 0) {
                    return true;
                }
                for (int i = 0; i < event.getPointerCount(); ++i) {
                    if (event.getPointerId(i) != editPointer) {
                        continue;
                    }
                    float x = Math.max(0.02f * getWidth(),
                            Math.min(0.98f * getWidth(), event.getX(i) - dragOffsetX));
                    float y = Math.max(0.02f * getHeight(),
                            Math.min(0.98f * getHeight(), event.getY(i) - dragOffsetY));
                    if (selectedButton != null) {
                        selectedButton.fx = x / getWidth();
                        selectedButton.fy = y / getHeight();
                    } else if (stickSelected) {
                        stickFx = x / getWidth();
                        stickFy = y / getHeight();
                    }
                    applyLayout(getWidth(), getHeight());
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_UP: {
                if (editPointer >= 0 && (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL
                        || event.getPointerId(index) == editPointer)) {
                    editPointer = -1;
                    saveLayout();
                }
                return true;
            }
            default:
                return true;
        }
    }

    private void drawEditPanel(Canvas canvas) {
        if (stickSelected) {
            stroke.setColor(Color.argb(255, 255, 255, 80));
            canvas.drawCircle(leftStick.defaultX, leftStick.defaultY,
                    leftStick.radius + 5 * density, stroke);
        }
        String[] labels = {"-", "+", "RESET", "LISTO"};
        for (int i = 0; i < editPanelX.length; ++i) {
            hexPath(editPanelX[i], editPanelY, editPanelRadius);
            drawHud(canvas, i == 3 ? 80 : 90, i == 3 ? 230 : 215, i == 3 ? 120 : 255, false);
            float size = (labels[i].length() > 1 ? 10 : 20) * density * scale;
            text.setTextSize(size);
            canvas.drawText(labels[i], editPanelX[i], editPanelY + size * 0.35f, text);
        }
        float hint = 11 * density * scale;
        text.setTextSize(hint);
        canvas.drawText("Toca un botón y arrástralo. Con - y + cambias su tamaño.",
                0.5f * getWidth(), editPanelY - editPanelRadius - 16 * density, text);
    }

    void setResolutionLabel(int percent) {
        resButton.label = percent + "%";
        invalidate();
    }

    void setGraphicsLabel(String label) {
        gfxButton.label = label;
        invalidate();
    }

    void setShadowsOff(boolean off) {
        shdButton.label = off ? "SOM-" : "SOM+";
        invalidate();
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    void setScale(float scale) {
        this.scale = scale;
        if (getWidth() > 0) {
            onSizeChanged(getWidth(), getHeight(), getWidth(), getHeight());
            invalidate();
        }
    }

    void setHaptics(boolean haptics) {
        this.haptics = haptics;
    }

    // Touch camera: horizontal and vertical sensitivity (1 = full turn for a 6 dp drag per 16 ms)
    // and whether dragging up looks down.
    void setLook(float sensitivityX, float sensitivityY, boolean invertY) {
        this.lookSensX = Math.max(0.1f, Math.min(8, sensitivityX));
        this.lookSensY = Math.max(0.1f, Math.min(8, sensitivityY));
        this.invertY = invertY;
    }

    // Drag speed (fraction of full deflection) -> stick value, with the dead-zone compensation.
    private static float lookAxis(float value) {
        float magnitude = Math.abs(value);
        if (magnitude < LOOK_JITTER) {
            return 0;
        }
        float out = LOOK_DEADZONE + (1 - LOOK_DEADZONE) * Math.min(1, magnitude);
        return value < 0 ? -out : out;
    }

    private static float smoothLook(float current, float target) {
        float value = current * LOOK_SMOOTHING + target * (1 - LOOK_SMOOTHING);
        return target == 0 && Math.abs(value) < 0.02f ? 0 : value;
    }

    private void startCamera(int pointer, float x, float y) {
        cameraPointer = pointer;
        cameraLastX = cameraDrawX = x;
        cameraLastY = cameraDrawY = y;
        cameraAccX = 0;
        cameraAccY = 0;
        cameraLastTick = android.os.SystemClock.uptimeMillis();
        removeCallbacks(cameraTick);
        postDelayed(cameraTick, CAMERA_TICK_MS);
    }

    private void stopCamera() {
        cameraPointer = -1;
        cameraAccX = 0;
        cameraAccY = 0;
        cameraX = 0;
        cameraY = 0;
        removeCallbacks(cameraTick);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(cameraTick);
        super.onDetachedFromWindow();
    }

    void setStickRedrawLimit(long milliseconds) {
        stickRedrawMs = Math.max(0, milliseconds);
    }

    // At once for presses and releases; stick moves are spaced stickRedrawMs apart, the last one
    // always drawn.
    private void redraw(boolean now) {
        long time = android.os.SystemClock.uptimeMillis();
        if (now || stickRedrawMs == 0 || time - lastRedraw >= stickRedrawMs) {
            if (redrawPosted) {
                removeCallbacks(delayedRedraw);
                redrawPosted = false;
            }
            lastRedraw = time;
            invalidate();
        } else if (!redrawPosted) {
            redrawPosted = true;
            postDelayed(delayedRedraw, stickRedrawMs - (time - lastRedraw));
        }
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        applyLayout(width, height);
        editPanelY = 0.56f * height;
        editPanelRadius = 26 * density * scale;
        editPanelX[0] = 0.37f * width;
        editPanelX[1] = 0.45f * width;
        editPanelX[2] = 0.55f * width;
        editPanelX[3] = 0.65f * width;
        doneX = 0.5f * width;
        doneY = 0.08f * height;
        doneRadius = 30 * density * scale;
        text.setTextSize(13 * density * scale);
    }

    private static float clamp(float value) {
        return Math.max(-1, Math.min(1, value));
    }

    private Button hitButton(float x, float y) {
        Button best = null;
        float bestDistance = Float.MAX_VALUE;
        for (Button button : buttons) {
            float dx = x - button.cx, dy = y - button.cy;
            float distance = dx * dx + dy * dy;
            float reach = button.radius * 1.3f;
            if (distance <= reach * reach && distance < bestDistance) {
                best = button;
                bestDistance = distance;
            }
        }
        return best;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        if (editing) {
            return handleEditTouch(event, action, index);
        }
        if (hidden || ignoreUntilUp) {
            if (hidden && (action == MotionEvent.ACTION_DOWN
                    || action == MotionEvent.ACTION_POINTER_DOWN)) {
                float x = event.getX(index), y = event.getY(index);
                float dx = x - doneX, dy = y - doneY;
                if (dx * dx + dy * dy <= doneRadius * doneRadius * 1.7f) {
                    // LISTO: the frame is saved with the marks, the controls come back (this touch
                    // goes nowhere).
                    float[] points = new float[marks.size() * 2];
                    for (int i = 0; i < marks.size(); ++i) {
                        points[i * 2] = marks.get(i)[0];
                        points[i * 2 + 1] = marks.get(i)[1];
                    }
                    if (listener != null) {
                        listener.onBug(points, getWidth(), getHeight());
                    }
                    hidden = false;
                    marks.clear();
                    ignoreUntilUp = true;
                } else {
                    marks.add(new float[] {x, y});
                    if (haptics) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                }
                invalidate();
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                ignoreUntilUp = false;
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int pointer = event.getPointerId(index);
                float x = event.getX(index), y = event.getY(index);
                Button button = hitButton(x, y);
                if (button != null && button.bits == BUG) {
                    if (haptics) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    hideForBug();
                    return true;
                } else if (button != null && button.bits == EDIT) {
                    if (haptics) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    startEditing();
                    return true;
                } else if (button != null && button.bits == AIM) {
                    if (haptics) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    cycleAim();
                    return true;
                } else if (button != null
                        && (button.bits == RES || button.bits == GFX || button.bits == SHD)) {
                    if (haptics) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    if (listener != null) {
                        if (button.bits == RES) {
                            listener.onResolution();
                        } else if (button.bits == GFX) {
                            listener.onGraphics();
                        } else {
                            listener.onShadows();
                        }
                    }
                    return true;
                } else if (button != null && button.pointer < 0) {
                    button.pointer = pointer;
                    if (haptics) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                } else {
                    if (x < getWidth() * 0.5f) {
                        if (leftStick.pointer < 0) {
                            leftStick.pointer = pointer;
                            leftStick.originX = leftStick.x = x;
                            leftStick.originY = leftStick.y = y;
                        }
                    } else if (cameraPointer < 0) {
                        startCamera(pointer, x, y);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); ++i) {
                    int pointer = event.getPointerId(i);
                    if (pointer == cameraPointer) {
                        float cx = event.getX(i), cy = event.getY(i);
                        cameraAccX += cx - cameraLastX;
                        cameraAccY += cy - cameraLastY;
                        cameraLastX = cameraDrawX = cx;
                        cameraLastY = cameraDrawY = cy;
                    }
                    for (Stick stick : new Stick[] {leftStick}) {
                        if (stick.pointer != pointer) {
                            continue;
                        }
                        stick.x = event.getX(i);
                        stick.y = event.getY(i);
                        float dx = stick.x - stick.originX, dy = stick.y - stick.originY;
                        float length = (float) Math.sqrt(dx * dx + dy * dy);
                        if (stick.follow && length > stick.radius) {
                            // The centre follows the finger, so the stick stays at full tilt.
                            float excess = (length - stick.radius) / length;
                            stick.originX += dx * excess;
                            stick.originY += dy * excess;
                        }
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                for (int i = 0; i < event.getPointerCount(); ++i) {
                    if (action != MotionEvent.ACTION_CANCEL && i != index) {
                        continue;
                    }
                    int pointer = event.getPointerId(i);
                    for (Button button : buttons) {
                        if (button.pointer == pointer) {
                            button.pointer = -1;
                        }
                    }
                    if (leftStick.pointer == pointer) {
                        leftStick.pointer = -1;
                    }
                    if (cameraPointer == pointer) {
                        stopCamera();
                    }
                }
                break;
            }
            default:
                return true;
        }
        sendState(action != MotionEvent.ACTION_MOVE);
        return true;
    }

    // BUG: every button and stick released (the game sees an idle pad); only LISTO and the marks
    // are drawn until LISTO saves the frame.
    private void hideForBug() {
        for (Button button : buttons) {
            button.pointer = -1;
        }
        leftStick.pointer = -1;
        stopCamera();
        hidden = true;
        ignoreUntilUp = true;
        marks.clear();
        sendState(true);
        invalidate();
    }

    private void sendState(boolean pressOrRelease) {
        int bits = 0;
        for (Button button : buttons) {
            if (button.pointer >= 0) {
                bits |= button.bits;
            }
        }
        int lx = Math.round(leftStick.valueX() * 32767), ly = Math.round(leftStick.valueY() * 32767);
        int rx = Math.round(cameraX * 32767), ry = Math.round(cameraY * 32767);
        boolean changed = bits != lastButtons || lx != lastLX || ly != lastLY || rx != lastRX
                || ry != lastRY;
        if (!changed) {
            return;
        }
        boolean buttonsChanged = bits != lastButtons;
        lastButtons = bits;
        lastLX = lx;
        lastLY = ly;
        lastRX = rx;
        lastRY = ry;
        if (listener != null) {
            listener.onPad(bits & 0xFFFF, (bits & LEFT_TRIGGER) != 0 ? 255 : 0,
                    (bits & RIGHT_TRIGGER) != 0 ? 255 : 0, lx, ly, rx, ry);
        }
        redraw(pressOrRelease || buttonsChanged);
    }

    // ---- Halo 4 look: cold cyan hologram, hexagons and cut-corner panels, dark glass fill. ----

    // A hexagon (points left and right) in `path`.
    private void hexPath(float cx, float cy, float radius) {
        path.reset();
        for (int i = 0; i < 6; ++i) {
            double angle = Math.PI / 3 * i;
            float x = cx + radius * (float) Math.cos(angle);
            float y = cy + radius * (float) Math.sin(angle);
            if (i == 0) {
                path.moveTo(x, y);
            } else {
                path.lineTo(x, y);
            }
        }
        path.close();
    }

    // A wide panel with cut corners in `path` (shoulders, triggers, BACK and START).
    private void panelPath(float cx, float cy, float halfW, float halfH, float cut) {
        path.reset();
        path.moveTo(cx - halfW + cut, cy - halfH);
        path.lineTo(cx + halfW - cut, cy - halfH);
        path.lineTo(cx + halfW, cy - halfH + cut);
        path.lineTo(cx + halfW, cy + halfH - cut);
        path.lineTo(cx + halfW - cut, cy + halfH);
        path.lineTo(cx - halfW + cut, cy + halfH);
        path.lineTo(cx - halfW, cy + halfH - cut);
        path.lineTo(cx - halfW, cy - halfH + cut);
        path.close();
    }

    // Draws `path` in the HUD style: dark glass, a soft halo, then a crisp lit edge.
    private void drawHud(Canvas canvas, int r, int g, int b, boolean pressed) {
        fill.setColor(pressed ? Color.argb(165, r / 2, g / 2, b / 2) : Color.argb(100, 6, 22, 36));
        canvas.drawPath(path, fill);
        stroke.setStrokeWidth((pressed ? 7 : 5) * density);
        stroke.setColor(Color.argb(pressed ? 95 : 38, r, g, b));
        canvas.drawPath(path, stroke);
        stroke.setStrokeWidth(2.2f * density);
        stroke.setColor(Color.argb(pressed ? 255 : 205, Math.min(255, r + 40),
                Math.min(255, g + 40), Math.min(255, b + 40)));
        canvas.drawPath(path, stroke);
        stroke.setStrokeWidth(2 * density);
    }

    private void drawStick(Canvas canvas, Stick stick) {
        float baseX = stick.pointer >= 0 ? stick.originX : stick.defaultX;
        float baseY = stick.pointer >= 0 ? stick.originY : stick.defaultY;
        boolean active = stick.pointer >= 0;
        hexPath(baseX, baseY, stick.radius);
        fill.setColor(Color.argb(active ? 55 : 28, 6, 22, 36));
        canvas.drawPath(path, fill);
        stroke.setStrokeWidth(4 * density);
        stroke.setColor(Color.argb(active ? 70 : 30, 90, 215, 255));
        canvas.drawPath(path, stroke);
        stroke.setStrokeWidth(2 * density);
        stroke.setColor(Color.argb(active ? 220 : 130, 130, 225, 255));
        canvas.drawPath(path, stroke);
        hexPath(baseX, baseY, stick.radius * 0.84f);
        stroke.setStrokeWidth(density);
        stroke.setColor(Color.argb(70, 130, 225, 255));
        canvas.drawPath(path, stroke);
        stroke.setStrokeWidth(2 * density);
        float knobX = baseX + stick.valueX() * stick.radius;
        float knobY = baseY - stick.valueY() * stick.radius;
        hexPath(knobX, knobY, stick.radius * 0.42f);
        fill.setColor(Color.argb(active ? 150 : 70, 90, 215, 255));
        canvas.drawPath(path, fill);
        stroke.setColor(Color.argb(active ? 255 : 150, 170, 235, 255));
        canvas.drawPath(path, stroke);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (hidden) {
            // The marks (rings, so the bug under them stays visible), a hint and LISTO.
            stroke.setColor(Color.rgb(0, 255, 255));
            for (float[] mark : marks) {
                canvas.drawCircle(mark[0], mark[1], 22 * density, stroke);
                canvas.drawCircle(mark[0], mark[1], 3 * density, stroke);
            }
            fill.setColor(Color.argb(150, 255, 60, 160));
            canvas.drawCircle(doneX, doneY, doneRadius, fill);
            stroke.setColor(Color.argb(230, 255, 255, 255));
            canvas.drawCircle(doneX, doneY, doneRadius, stroke);
            float size = 11 * density * scale;
            text.setTextSize(size);
            canvas.drawText("LISTO", doneX, doneY + size * 0.35f, text);
            canvas.drawText(marks.isEmpty() ? "Toca donde está el fallo" : marks.size() + " marcado",
                    doneX, doneY + doneRadius + 18 * density, text);
            return;
        }
        if (editing) {
            fill.setColor(Color.argb(110, 0, 0, 0));
            canvas.drawRect(0, 0, getWidth(), getHeight(), fill);
        }
        drawStick(canvas, leftStick);
        if (cameraPointer >= 0) {
            // A small hexagon under the camera finger.
            hexPath(cameraDrawX, cameraDrawY, 26 * density * scale);
            fill.setColor(Color.argb(35, 90, 215, 255));
            canvas.drawPath(path, fill);
            stroke.setColor(Color.argb(120, 130, 225, 255));
            canvas.drawPath(path, stroke);
        }
        for (Button button : buttons) {
            boolean pressed = button.pointer >= 0;
            int color = button.color;
            boolean plain = Color.red(color) == 200 && Color.green(color) == 200
                    && Color.blue(color) == 200;
            int r = plain ? 90 : Color.red(color);
            int g = plain ? 215 : Color.green(color);
            int b = plain ? 255 : Color.blue(color);
            boolean wide = button.bits == LEFT_SHOULDER || button.bits == RIGHT_SHOULDER
                    || button.bits == LEFT_TRIGGER || button.bits == RIGHT_TRIGGER
                    || button.bits == BACK || button.bits == START;
            if (wide) {
                panelPath(button.cx, button.cy, button.radius * 1.1f, button.radius * 0.78f,
                        button.radius * 0.3f);
            } else {
                hexPath(button.cx, button.cy, button.radius);
            }
            drawHud(canvas, r, g, b, pressed);
            if (!wide) {
                hexPath(button.cx, button.cy, button.radius * 0.78f);
                stroke.setStrokeWidth(density);
                stroke.setColor(Color.argb(pressed ? 160 : 70, r, g, b));
                canvas.drawPath(path, stroke);
                stroke.setStrokeWidth(2 * density);
            }
            float size = (button.label.length() > 2 ? 9 : 13) * density * scale;
            text.setTextSize(size);
            text.setColor(Color.argb(pressed ? 255 : 230, Math.min(255, r + 90),
                    Math.min(255, g + 90), Math.min(255, b + 90)));
            canvas.drawText(button.label, button.cx, button.cy + size * 0.35f, text);
            if (editing && button == selectedButton) {
                stroke.setColor(Color.argb(255, 255, 255, 80));
                canvas.drawCircle(button.cx, button.cy, button.radius + 5 * density, stroke);
            }
        }
        text.setColor(Color.argb(200, 255, 255, 255));
        if (editing) {
            drawEditPanel(canvas);
        }
    }
}
