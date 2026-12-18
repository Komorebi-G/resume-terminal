/* Added for Resume Terminal, 2026-10-05. SPDX-License-Identifier: Apache-2.0 */
package com.termux.view;

import android.app.Activity;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TerminalTransport;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;

/** Verify terminal geometry and touch routing, without relying on frame timing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class TerminalResizeTest {
    private TerminalView view;
    private final List<Integer> rowsSent = new ArrayList<>();
    private int inputBytesSent;
    private final List<String> inputWrites = new ArrayList<>();
    private int screenUpdates;
    private int singleTapCount;

    @Before public void setUp() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        view = new TerminalView(activity, null);
        view.setTerminalViewClient(defaults(TerminalViewClient.class));
        view.setTextSize(16);
        activity.setContentView(view);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        view.layout(0, 0, 800, 800);
        TerminalTransport transport = new TerminalTransport() {
            public void start(TerminalSession session, int cols, int rows, int width, int height) {}
            public void write(byte[] data, int offset, int count) {
                inputBytesSent += count;
                inputWrites.add(new String(data, offset, count, java.nio.charset.StandardCharsets.UTF_8));
            }
            public void updateSize(int cols, int rows, int width, int height) { rowsSent.add(rows); }
            public void close() {}
        };
        view.attachSession(new TerminalSession(transport, 200, defaults(TerminalSessionClient.class)));
    }

    private <T> T defaults(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> {
                if (method.getName().equals("onSingleTapUp")) singleTapCount++;
                if (method.getName().equals("onTextChanged")) screenUpdates++;
                if (method.getReturnType() == boolean.class) return false;
                if (method.getReturnType() == float.class) return 1f;
                if (method.getReturnType() == int.class) return 0;
                return null;
            }));
    }

    private void beginIme() {
        view.setMokeImeAnimationRunning(true);
    }

    private void endIme() {
        view.setMokeImeAnimationRunning(false);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    @Test public void keyboardFramesSendOnlyTheFinalRows() {
        int originalRows = view.mEmulator.mRows;
        beginIme();
        for (int height = 780; height >= 480; height -= 20) view.layout(0, 0, 800, height);
        assertEquals(originalRows, view.mEmulator.mRows);
        assertTrue(rowsSent.isEmpty());
        endIme();
        int expected = (view.getHeight() - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing;
        assertEquals(expected, view.mEmulator.mRows);
        assertEquals(List.of(expected), rowsSent);
    }

    @Test public void outputDuringAnimationKeepsTheGridAndText() {
        int originalRows = view.mEmulator.mRows;
        beginIme();
        view.layout(0, 0, 800, 480);
        byte[] output = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(output, output.length);
        view.onScreenUpdated();
        assertEquals(originalRows, view.mEmulator.mRows);
        assertTrue(rowsSent.isEmpty());
        endIme();
        assertEquals(1, rowsSent.size());
        assertTrue(view.mEmulator.getScreen().getSelectedText(0, 0, view.mEmulator.mColumns,
            view.mEmulator.mRows - 1).contains("hello"));
    }

    @Test public void cancelledAnimationAtOriginalHeightSendsNothing() {
        beginIme();
        view.layout(0, 0, 800, 480);
        view.layout(0, 0, 800, 800);
        endIme();
        assertTrue(rowsSent.isEmpty());
    }

    @Test public void columnChangesDuringAnimationRemainImmediate() {
        int columns = view.mEmulator.mColumns;
        beginIme();
        view.layout(0, 0, 600, 480);
        assertTrue(view.mEmulator.mColumns < columns);
        assertEquals(1, rowsSent.size());
        endIme();
        assertEquals(1, rowsSent.size());
    }

    @Test public void ordinaryLayoutChangesRemainImmediate() {
        view.layout(0, 0, 800, 480);
        assertEquals(1, rowsSent.size());
    }

    @Test public void keyboardTargetAppliesImmediatelyAfterWaitingForEditorIme() {
        int originalRows = view.mEmulator.mRows;
        beginIme(); // Editor mounted, keyboard height not known yet.
        view.setMokeViewportHeight(720);
        view.layout(0, 0, 800, 720);
        assertEquals(originalRows, view.mEmulator.mRows);
        assertTrue(rowsSent.isEmpty());

        // Commit the known keyboard target before the system animation ends.
        view.setMokeViewportHeight(480);
        view.setMokeImeAnimationRunning(false);
        view.layout(0, 0, 800, 480);
        int expected = (480 - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing;
        assertEquals(expected, view.mEmulator.mRows);
        assertEquals(List.of(expected), rowsSent);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        // Intermediate system frames reuse the same endpoint; no final second reflow.
        for (int i = 0; i < 12; i++) {
            view.layout(0, 0, 800, 480);
            view.updateSize();
        }
        assertEquals(List.of(expected), rowsSent);
        assertEquals(0, inputBytesSent);
    }

    @Test public void detachedViewDoesNotSendAPendingResize() {
        beginIme();
        view.layout(0, 0, 800, 480);
        view.setMokeImeAnimationRunning(false);
        ((android.view.ViewGroup) view.getParent()).removeView(view);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue(rowsSent.isEmpty());
    }

    @Test public void localHistoryScrollClampsAndReversesWithoutSendingKeys() {
        byte[] output = "history\r\n".repeat(180).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(output, output.length);
        view.onScreenUpdated();
        int historyRows = view.mEmulator.getScreen().getActiveTranscriptRows();
        assertTrue(historyRows > 20);
        view.doScroll(null, -1000);
        assertEquals(-historyRows, view.mTopRow);
        view.doScroll(null, 17);
        assertEquals(-historyRows + 17, view.mTopRow);
        view.doScroll(null, 1000);
        assertEquals(0, view.mTopRow);
        assertEquals(0, inputBytesSent);
    }

    @Test public void queuedOutputLargerThanOneParseBatchIsFullyDrained() {
        byte[] output = ("large output\r\n".repeat(1800) + "最后一个🙂").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mTermSession.processToEmulator(output, output.length);
        drainOutput();
        assertTrue(view.mEmulator.getScreen().getTranscriptText().contains("最后一个🙂"));
        assertEquals(0, inputBytesSent);
    }

    @Test public void historyTextStaysInViewWhenOutputArrivesAndKeyboardResizes() {
        StringBuilder initial = new StringBuilder();
        for (int i = 0; i < 120; i++) initial.append("line ").append(i).append("\r\n");
        byte[] bytes = initial.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
        view.doScroll(null, -20);
        String visible = view.mEmulator.getScreen().getSelectedText(0, view.mTopRow,
            view.mEmulator.mColumns, view.mTopRow);
        byte[] more = "new output\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(more, more.length);
        view.onScreenUpdated();
        assertEquals(visible, view.mEmulator.getScreen().getSelectedText(0, view.mTopRow,
            view.mEmulator.mColumns, view.mTopRow));
        view.layout(0, 0, 800, 480);
        assertEquals(visible, view.mEmulator.getScreen().getSelectedText(0, view.mTopRow,
            view.mEmulator.mColumns, view.mTopRow));
        assertEquals(0, inputBytesSent);
    }

    @Test public void finishingTransportPreservesQueuedOutputBeforeExitStatus() {
        byte[] output = ("large output\r\n".repeat(1800) + "最后一个🙂").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mTermSession.processToEmulator(output, output.length);
        view.mTermSession.onTransportFinished(0);
        drainOutput();
        String text = view.mEmulator.getScreen().getTranscriptText();
        assertTrue(text.contains("最后一个🙂"));
        assertFalse(view.mTermSession.isRunning());
        assertEquals(0, inputBytesSent);
    }

    @Test public void terminalTapDoesNotWaitForADoubleTapTimeout() {
        long now = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent down = android.view.MotionEvent.obtain(now, now,
            android.view.MotionEvent.ACTION_DOWN, 24f, 24f, 0);
        android.view.MotionEvent up = android.view.MotionEvent.obtain(now, now + 80,
            android.view.MotionEvent.ACTION_UP, 24f, 24f, 0);
        view.onTouchEvent(down);
        view.onTouchEvent(up);
        assertEquals("tap must dispatch on release, before advancing the main looper", 1, singleTapCount);
        down.recycle();
        up.recycle();
    }

    @Test public void finalGridUsesTheClippedViewportInsteadOfTheLargerNativeView() {
        beginIme();
        view.setMokeViewportHeight(480);
        endIme();
        assertEquals(800, view.getHeight());
        assertEquals((480 - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing,
            view.mEmulator.mRows);
        assertEquals(1, rowsSent.size());
    }

    @Test public void terminalTouchTapWithMouseTrackingStillRequestsLocalKeyboard() {
        tapWithMouseTracking(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        assertEquals("finger tap must request the keyboard even in a mouse-aware program", 1, singleTapCount);
        assertTrue("remote mouse click must still be sent", inputBytesSent > 0);
    }

    @Test public void physicalMouseClickWithMouseTrackingStaysRemote() {
        tapWithMouseTracking(android.view.InputDevice.SOURCE_MOUSE);
        assertEquals(0, singleTapCount);
        assertTrue("remote mouse click must still be sent", inputBytesSent > 0);
    }

    private void tapWithMouseTracking(int source) {
        byte[] enableMouse = "\u001b[?1000h".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(enableMouse, enableMouse.length);
        long now = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent down = android.view.MotionEvent.obtain(now, now,
            android.view.MotionEvent.ACTION_DOWN, 24f, 24f, 0);
        android.view.MotionEvent up = android.view.MotionEvent.obtain(now, now + 80,
            android.view.MotionEvent.ACTION_UP, 24f, 24f, 0);
        down.setSource(source);
        up.setSource(source);
        view.onTouchEvent(down);
        view.onTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    private void drainOutput() {
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2));
    }

    @Test public void subRowHistoryDragMovesContinuouslyAndKeepsTouchCoordinatesAligned() {
        byte[] bytes = "history\r\n".repeat(120).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
        float spacing = view.mRenderer.mFontLineSpacing;
        view.doScrollPixels(-spacing / 4f);
        assertEquals(-1, view.getTopRow());
        assertEquals(spacing * 0.75f, view.mScrollOffsetPixels, 0.001f);
        view.doScrollPixels(-spacing / 4f);
        assertEquals(-1, view.getTopRow());
        assertEquals(spacing / 2f, view.mScrollOffsetPixels, 0.001f);
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_DOWN, 10f,
            view.mRenderer.mFontLineSpacingAndAscent + spacing * 0.75f, 0);
        assertEquals(0, view.getColumnAndRow(event, true)[1]);
        assertEquals(Math.round(spacing / 2f), view.getPointY(0));
        event.recycle();
        view.doScrollPixels(spacing / 2f);
        assertEquals(0, view.getTopRow());
        assertEquals(0f, view.mScrollOffsetPixels, 0f);
        assertEquals(0, inputBytesSent);
    }

    @Test public void fractionalHistoryPositionSurvivesArrivingOutputAndResize() {
        byte[] bytes = "history\r\n".repeat(120).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
        view.doScrollPixels(-view.mRenderer.mFontLineSpacing * 20.25f);
        float offset = view.mScrollOffsetPixels;
        String visible = view.mEmulator.getScreen().getSelectedText(0, view.mTopRow, 20, view.mTopRow);
        byte[] more = "new\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(more, more.length);
        view.onScreenUpdated();
        view.layout(0, 0, 800, 480);
        assertEquals(offset, view.mScrollOffsetPixels, 0f);
        assertEquals(visible, view.mEmulator.getScreen().getSelectedText(0, view.mTopRow, 20, view.mTopRow));
        view.mokeScrollToBottom();
        assertEquals(0f, view.mScrollOffsetPixels, 0f);
    }

    @Test public void historyNotificationsCoalesceToTheCurrentPosition() {
        byte[] bytes = "history\r\n".repeat(120).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
        List<Integer> positions = new ArrayList<>();
        view.mokeOnTopRowChanged = positions::add;
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(800, 800,
            android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
        view.doScroll(null, -2);
        view.draw(canvas);
        view.doScroll(null, -3);
        view.draw(canvas);
        assertTrue("drawing must not write host UI state synchronously", positions.isEmpty());
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals("queued notifications must not replay obsolete history rows", List.of(-5), positions);
        view.mokeScrollToBottom();
        view.draw(canvas);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(List.of(-5, 0), positions);
        bitmap.recycle();
    }

    @Test public void selectionDragUsesTheRenderedRowsAtDifferentFontsAndSpacing() {
        byte[] bytes = "history\r\n".repeat(120).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
        for (int textSize : new int[]{12, 20, 32}) {
            for (float lineSpacing : new float[]{0.7f, 1f, 1.3f}) {
                view.setTextSize(textSize);
                view.setFontSpacing(lineSpacing, 0f);
                view.mokeScrollToBottom();
                float spacing = view.mRenderer.mFontLineSpacing;
                view.doScrollPixels(-spacing * 10.25f);
                int expectedRow = 0;
                float y = (expectedRow - view.getTopRow() + 0.25f) * spacing +
                    view.mRenderer.mFontLineSpacingAndAscent - view.mScrollOffsetPixels;
                android.view.MotionEvent touch = android.view.MotionEvent.obtain(0, 0,
                    android.view.MotionEvent.ACTION_MOVE, 12f, y, 0);
                assertEquals("drag row at font/spacing " + textSize + "/" + lineSpacing,
                    expectedRow, view.getCursorY(y));
                assertEquals("long press and drag must agree on the text row",
                    expectedRow, view.getColumnAndRow(touch, true)[1]);
                touch.recycle();
            }
        }
        assertEquals("selecting history must never emit terminal keys", 0, inputBytesSent);
    }

    @Test public void detachedViewCancelsQueuedHistoryNotification() {
        byte[] bytes = "history\r\n".repeat(120).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
        List<Integer> positions = new ArrayList<>();
        view.mokeOnTopRowChanged = positions::add;
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(800, 800,
            android.graphics.Bitmap.Config.ARGB_8888);
        view.doScroll(null, -5);
        view.draw(new android.graphics.Canvas(bitmap));
        ((android.view.ViewGroup) view.getParent()).removeView(view);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue("a disposed terminal must not post a stale history position to its host", positions.isEmpty());
        bitmap.recycle();
    }

    @Test public void remoteScrollReportsShareAFrameWriteAndDoNotOvertakeTyping() {
        byte[] mode = "\u001b[?1049h\u001b[?1000h\u001b[?1006h".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(mode, mode.length);
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_MOVE, 24f, 24f, 0);
        view.doScroll(event, -3);
        view.doScroll(event, -2);
        assertTrue("network writes wait for the display frame", inputWrites.isEmpty());
        view.mTermSession.write("typed");
        assertEquals(2, inputWrites.size());
        assertEquals("the first batch is capped at three wheel reports", 3,
            inputWrites.get(0).split("\\Q\u001b[<64;\\E", -1).length - 1);
        assertEquals("typed", inputWrites.get(1));
        android.view.MotionEvent stop = android.view.MotionEvent.obtain(event);
        stop.setAction(android.view.MotionEvent.ACTION_CANCEL);
        view.onTouchEvent(stop);
        view.onScreenUpdated(); // A delayed repaint must not release the remaining two reports.
        drainOutput();
        assertEquals("stopping must drop unsent rows without resending the flushed batch", 2, inputWrites.size());
        stop.recycle();
        event.recycle();
    }

    @Test public void stoppedRemoteScrollCancelsTheFrameBatchBeforeTyping() {
        byte[] mode = "\u001b[?1049h\u001b[?1000h\u001b[?1006h".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(mode, mode.length);
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_MOVE, 24f, 24f, 0);
        view.doScroll(event, -3);
        view.doScroll(event, -2);
        assertTrue(inputWrites.isEmpty());
        android.view.MotionEvent stop = android.view.MotionEvent.obtain(event);
        stop.setAction(android.view.MotionEvent.ACTION_CANCEL);
        view.onTouchEvent(stop);
        view.mTermSession.write("typed after stop");
        view.onScreenUpdated();
        drainOutput();
        assertEquals("a stopped gesture must cancel both its frame batch and remaining rows",
            List.of("typed after stop"), inputWrites);
        stop.recycle();
        event.recycle();
    }

    @Test public void healthyRemoteWheelKeepsFollowingDragEvenWhenTheTuiSkipsRepaints() {
        enableRemoteWheel();
        view.mokeRemoteLatencyMillis = 20;
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_MOVE, 24f, 24f, 0);
        for (int move = 0; move < 20; move++) {
            view.doScroll(event, -2);
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        }
        int reports = wheelReports();
        assertEquals("a healthy connection gets three responsive batches, then waits for the TUI", 9, reports);
        view.onScreenUpdated();
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        assertEquals("a late old repaint must not release the entire outstanding budget", reports, wheelReports());
        view.onScreenUpdated();
        view.onScreenUpdated();
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        assertTrue("further repaints let one new bounded batch follow the TUI", wheelReports() > reports && wheelReports() <= reports + 3);
        reports = wheelReports();
        android.view.MotionEvent stop = android.view.MotionEvent.obtain(event);
        stop.setAction(android.view.MotionEvent.ACTION_CANCEL);
        view.onTouchEvent(stop);
        drainOutput();
        assertEquals("ending the gesture still cancels its unsent rows", reports, wheelReports());
        stop.recycle();
        event.recycle();
    }

    @Test public void slowRemoteWheelRemainsBoundedUntilRepaintAndStopsWithoutBacklog() {
        enableRemoteWheel();
        view.mokeRemoteLatencyMillis = 600;
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_MOVE, 24f, 24f, 0);
        for (int move = 0; move < 20; move++) {
            view.doScroll(event, -2);
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        }
        int reports = wheelReports();
        assertTrue("a slow route keeps only one small batch in flight before its repaint", reports > 0 && reports <= 3);
        view.onScreenUpdated();
        for (int move = 0; move < 5; move++) {
            view.doScroll(event, -2);
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        }
        assertTrue("a repaint releases at most one small batch on a known slow route",
            wheelReports() > reports && wheelReports() <= reports + 3);
        reports = wheelReports();
        android.view.MotionEvent stop = android.view.MotionEvent.obtain(event);
        stop.setAction(android.view.MotionEvent.ACTION_CANCEL);
        view.onTouchEvent(stop);
        view.onScreenUpdated();
        drainOutput();
        assertEquals(reports, wheelReports());
        stop.recycle();
        event.recycle();
    }

    @Test public void resizeDropsOldWheelReportsAndRefreshesThePointerRow() {
        enableRemoteWheel();
        android.view.MotionEvent before = android.view.MotionEvent.obtain(10, 10,
            android.view.MotionEvent.ACTION_MOVE, 24f, 740f, 0);
        view.doScroll(before, -3);
        view.layout(0, 0, 800, 480);
        android.view.MotionEvent after = android.view.MotionEvent.obtain(10, 20,
            android.view.MotionEvent.ACTION_MOVE, 24f, 24f, 0);
        view.doScroll(after, -1);
        view.mTermSession.write("typed after resize");
        assertEquals(2, inputWrites.size());
        int row = view.getColumnAndRow(after, false)[1] + 1;
        assertTrue("new geometry must not reuse the old gesture's bottom/input-area row",
            inputWrites.get(0).endsWith(";" + row + "M"));
        assertEquals(1, wheelReports());
        assertEquals("typed after resize", inputWrites.get(1));
        before.recycle();
        after.recycle();
    }

    @Test public void oneMergedSlowRepaintDoesNotPermanentlyBlockTheNextGesture() {
        enableRemoteWheel();
        view.mokeRemoteLatencyMillis = 20;
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_MOVE, 24f, 24f, 0);
        for (int move = 0; move < 20; move++) {
            view.doScroll(event, -2);
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        }
        assertEquals(9, wheelReports());
        view.onScreenUpdated(); // The TUI consumed the whole burst but coalesced it into one late screen.
        android.view.MotionEvent stop = android.view.MotionEvent.obtain(event);
        stop.setAction(android.view.MotionEvent.ACTION_CANCEL);
        view.onTouchEvent(stop);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_100));
        assertEquals("retiring a flight window must not replay an ended gesture", 9, wheelReports());
        view.doScroll(event, -2); // A fresh gesture after retirement, without any unrelated remote output.
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20));
        assertTrue("a combined repaint must not leave subsequent gestures permanently blocked",
            wheelReports() > 9 && wheelReports() <= 12);
        view.onTouchEvent(stop);
        stop.recycle();
        event.recycle();
    }

    @Test public void expandedViewportUsesHistoryAndKeepsSelectionAndMouseCoordinatesAligned() {
        printHistory();
        view.setMokeViewportHeight(480);
        view.updateSize(); // Grid shrinks once while the real animated viewport is still 800 px tall.
        float spacing = view.mRenderer.mFontLineSpacing;
        assertEquals((int) Math.floor(-320f / spacing), view.getRenderTopRow());
        assertEquals(320, view.getPointY(0));
        assertEquals(0, view.getTopRow());
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_DOWN, 24f,
            view.mRenderer.mFontLineSpacingAndAscent + spacing * 0.5f, 0);
        assertEquals(view.getCursorY(event.getY()), view.getColumnAndRow(event, true)[1]);
        assertEquals(view.getColumnAndRow(event, true)[1], view.getColumnAndRow(event, false)[1]);

        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(800, 800,
            android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(android.graphics.Color.BLACK);
        view.draw(new android.graphics.Canvas(bitmap));
        int ink = 0;
        for (int y = 650; y < 770; y++) for (int x = 0; x < 120; x++)
            if (bitmap.getPixel(x, y) != android.graphics.Color.BLACK) ink++;
        assertTrue("history must paint the lower viewport instead of stopping at the smaller grid height", ink > 40);
        bitmap.recycle();
        event.recycle();

        view.doScrollPixels(-spacing / 2f);
        assertEquals("dragging during opening must start from the received text already in view",
            (int) Math.floor((-320f - spacing / 2f) / spacing), view.getTopRow());
        view.layout(0, 0, 800, 480);
        assertEquals("finishing the viewport animation must preserve that history anchor",
            view.getTopRow(), view.getRenderTopRow());
    }

    @Test public void closingViewportMovesLiveTextInPixelsAndPreservesDeepHistory() {
        printHistory();
        view.setMokeViewportHeight(800);
        view.updateSize();
        view.layout(0, 0, 800, 799);
        assertEquals(0, view.getRenderTopRow());
        assertEquals("one pixel of motion must not jump a whole text row", 1f, view.getRenderOffsetPixels(), 0f);
        view.layout(0, 0, 800, 480);
        assertEquals((int) Math.floor(320f / view.mRenderer.mFontLineSpacing), view.getRenderTopRow());
        float y = view.mRenderer.mFontLineSpacingAndAscent + view.mRenderer.mFontLineSpacing * .5f;
        android.view.MotionEvent event = android.view.MotionEvent.obtain(0, 0,
            android.view.MotionEvent.ACTION_DOWN, 24f, y, 0);
        assertEquals(view.getCursorY(y), view.getColumnAndRow(event, false)[1]);
        event.recycle();
        view.setTopRow(-30);
        assertEquals("deep history remains anchored while the viewport closes", -30, view.getRenderTopRow());
    }

    @Test public void viewportTargetChangesApplyEvenWhenTheVisibleViewDoesNotResize() {
        printHistory();
        view.setMokeViewportHeight(480);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals((480 - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing,
            view.mEmulator.mRows);
        assertEquals(800, view.getHeight());
        view.setMokeViewportHeight(800);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals((800 - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing,
            view.mEmulator.mRows);
        assertEquals(List.of((480 - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing,
            (800 - view.mRenderer.mFontLineSpacingAndAscent) / view.mRenderer.mFontLineSpacing), rowsSent);
    }

    private void enableRemoteWheel() {
        byte[] mode = "\u001b[?1049h\u001b[?1000h\u001b[?1006h".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(mode, mode.length);
    }

    private void printHistory() {
        StringBuilder lines = new StringBuilder();
        for (int row = 0; row < 160; row++) lines.append("viewport history ").append(row).append("\r\n");
        byte[] bytes = lines.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mEmulator.append(bytes, bytes.length);
        view.onScreenUpdated();
    }

    private int wheelReports() {
        return inputWrites.stream().mapToInt(write -> write.split("\\Q\u001b[<64;\\E", -1).length - 1).sum();
    }

    @Test public void networkChunksNotifyOncePerFrameAndKeepSplitUtf8AndAnsi() {
        byte[] bytes = "\u001b[31m中文🙂\u001b[0m".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : bytes) view.mTermSession.processToEmulator(new byte[]{b}, 1);
        assertEquals("network packets must not trigger their own UI updates", 0, screenUpdates);
        drainOutput();
        assertEquals(1, screenUpdates);
        assertTrue(view.mEmulator.getScreen().getTranscriptText().contains("中文🙂"));
    }

    @Test public void largeOutputYieldsAcrossFramesInsteadOfBlockingUntilDrained() {
        byte[] bytes = ("output\r\n".repeat(7500) + "end🙂").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mTermSession.processToEmulator(bytes, bytes.length);
        drainOutput();
        assertTrue("a burst bigger than a frame budget must yield", screenUpdates >= 2);
        assertTrue(view.mEmulator.getScreen().getTranscriptText().contains("end🙂"));
    }

    @Test public void backgroundSessionDrainsPendingOutputAndExitWithoutVsync() {
        byte[] bytes = "background🙂".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        view.mTermSession.processToEmulator(bytes, bytes.length);
        // Switch while a foreground parse is pending, as when the screen locks.
        view.mTermSession.setOutputFramePacing(false);
        view.mTermSession.onTransportFinished(0);
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(8));
        assertTrue(view.mEmulator.getScreen().getTranscriptText().contains("background🙂"));
        assertFalse(view.mTermSession.isRunning());
        assertEquals(1, screenUpdates);
    }
}
