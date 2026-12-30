package com.termux.app.vnc;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.text.InputType;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Shows the remote desktop and turns touch and keyboard input into VNC events.
 *
 * Touch: tap = left click, long press = right click, drag = move with the left button held
 * (or pan the view in pan mode), two-finger drag up/down = scroll wheel, pinch = zoom.
 */
public class VncView extends View {

    private RfbClient mClient;
    private Bitmap mBitmap;
    private final Matrix mMatrix = new Matrix();
    private final Matrix mInverse = new Matrix();
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private float mZoom = 1f, mPanX, mPanY;
    private boolean mPanMode;
    private boolean mViewOnly;
    private boolean mCtrlLatched, mAltLatched;
    private boolean mDragging;
    private float mScrollAccum;

    private final ScaleGestureDetector mScale;
    private final GestureDetector mGestures;

    public VncView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.BLACK);
        mScale = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(@NonNull ScaleGestureDetector d) {
                float old = mZoom;
                mZoom = Math.max(1f, Math.min(6f, mZoom * d.getScaleFactor()));
                // Keep the point between the fingers still.
                float f = mZoom / old;
                mPanX = d.getFocusX() - (d.getFocusX() - mPanX) * f;
                mPanY = d.getFocusY() - (d.getFocusY() - mPanY) * f;
                updateMatrix();
                return true;
            }
        });
        mGestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapConfirmed(@NonNull MotionEvent e) {
                if (mPanMode) return true;
                int[] p = toRemote(e.getX(), e.getY());
                click(p, 1);
                return true;
            }

            @Override
            public void onLongPress(@NonNull MotionEvent e) {
                if (mPanMode || mDragging) return;
                int[] p = toRemote(e.getX(), e.getY());
                click(p, 4);
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            }

            @Override
            public boolean onScroll(MotionEvent e1, @NonNull MotionEvent e2, float dx, float dy) {
                if (e2.getPointerCount() >= 2) {
                    if (mScale.isInProgress()) return true;
                    mScrollAccum += dy;
                    int step = (int) (40 * getResources().getDisplayMetrics().density);
                    int[] p = toRemote(e2.getX(), e2.getY());
                    while (Math.abs(mScrollAccum) >= step && mClient != null && !mViewOnly) {
                        mClient.scroll(p[0], p[1], mScrollAccum < 0);
                        mScrollAccum += mScrollAccum < 0 ? step : -step;
                    }
                    return true;
                }
                if (mPanMode) {
                    mPanX -= dx;
                    mPanY -= dy;
                    updateMatrix();
                    return true;
                }
                if (mClient != null && !mViewOnly) {
                    mDragging = true;
                    int[] p = toRemote(e2.getX(), e2.getY());
                    mClient.pointer(p[0], p[1], 1);
                }
                return true;
            }
        });
    }

    public void setClient(@Nullable RfbClient client, boolean viewOnly) {
        mClient = client;
        mViewOnly = viewOnly;
    }

    /** Called from the network thread after the framebuffer is (re)allocated. */
    public void onFramebufferResize(int w, int h) {
        post(() -> {
            mBitmap = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
            mZoom = 1f;
            mPanX = mPanY = 0;
            updateMatrix();
        });
    }

    /** Called from the network thread when pixels changed. */
    public void onFramebufferUpdate(int x, int y, int w, int h) {
        post(() -> {
            RfbClient c = mClient;
            Bitmap b = mBitmap;
            if (c == null || b == null || b.getWidth() != c.width || b.getHeight() != c.height) return;
            int[] px = c.pixels;
            if (x + w > c.width || y + h > c.height) return;
            b.setPixels(px, y * c.width + x, c.width, x, y, w, h);
            invalidate();
        });
    }

    public void setPanMode(boolean pan) {
        mPanMode = pan;
    }

    public boolean isPanMode() {
        return mPanMode;
    }

    public void latchCtrl() {
        mCtrlLatched = true;
    }

    public void latchAlt() {
        mAltLatched = true;
    }

    /** Send a key press and release, with any latched modifiers. */
    public void tapKey(int keysym) {
        if (mClient == null || mViewOnly) return;
        boolean ctrl = mCtrlLatched, alt = mAltLatched;
        mCtrlLatched = mAltLatched = false;
        if (ctrl) mClient.key(0xffe3, true);
        if (alt) mClient.key(0xffe9, true);
        mClient.key(keysym, true);
        mClient.key(keysym, false);
        if (alt) mClient.key(0xffe9, false);
        if (ctrl) mClient.key(0xffe3, false);
    }

    private void click(int[] p, int button) {
        if (mClient == null || mViewOnly) return;
        mClient.pointer(p[0], p[1], 0);
        mClient.pointer(p[0], p[1], button);
        mClient.pointer(p[0], p[1], 0);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        mScale.onTouchEvent(e);
        mGestures.onTouchEvent(e);
        int action = e.getActionMasked();
        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && mDragging) {
            mDragging = false;
            if (mClient != null) {
                int[] p = toRemote(e.getX(), e.getY());
                mClient.pointer(p[0], p[1], 0);
            }
        }
        if (action == MotionEvent.ACTION_UP) mScrollAccum = 0;
        return true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateMatrix();
    }

    private void updateMatrix() {
        if (mBitmap == null || getWidth() == 0) return;
        float fit = Math.min((float) getWidth() / mBitmap.getWidth(), (float) getHeight() / mBitmap.getHeight());
        float scale = fit * mZoom;
        float bw = mBitmap.getWidth() * scale, bh = mBitmap.getHeight() * scale;
        // Center when smaller than the view, otherwise keep the picture covering it.
        if (bw <= getWidth()) mPanX = (getWidth() - bw) / 2;
        else mPanX = Math.min(0, Math.max(getWidth() - bw, mPanX));
        if (bh <= getHeight()) mPanY = (getHeight() - bh) / 2;
        else mPanY = Math.min(0, Math.max(getHeight() - bh, mPanY));
        mMatrix.reset();
        mMatrix.postScale(scale, scale);
        mMatrix.postTranslate(mPanX, mPanY);
        mMatrix.invert(mInverse);
        invalidate();
    }

    private int[] toRemote(float x, float y) {
        float[] pt = {x, y};
        mInverse.mapPoints(pt);
        return new int[]{(int) pt[0], (int) pt[1]};
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (mBitmap != null) canvas.drawBitmap(mBitmap, mMatrix, mPaint);
    }

    // ---- keyboard ----

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return new BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                String s = text.toString();
                for (int i = 0; i < s.length(); ) {
                    int cp = s.codePointAt(i);
                    i += Character.charCount(cp);
                    tapKey(Keysyms.fromCodePoint(cp));
                }
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                for (int i = 0; i < Math.max(1, beforeLength); i++) tapKey(0xff08);
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                return event.getAction() == KeyEvent.ACTION_DOWN ? onKeyDown(event.getKeyCode(), event) : onKeyUp(event.getKeyCode(), event);
            }
        };
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event);
        int sym = Keysyms.fromKeyEvent(keyCode, event);
        if (sym == 0 || mClient == null || mViewOnly) return super.onKeyDown(keyCode, event);
        if (Keysyms.isModifier(sym)) {
            mClient.key(sym, true);
        } else {
            tapKeyWithHardwareModifiers(sym, event);
        }
        return true;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        int sym = Keysyms.fromKeyEvent(keyCode, event);
        if (sym != 0 && Keysyms.isModifier(sym) && mClient != null && !mViewOnly) {
            mClient.key(sym, false);
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void tapKeyWithHardwareModifiers(int sym, KeyEvent event) {
        // Hardware modifiers were already sent as their own key events.
        tapKey(sym);
    }
}
