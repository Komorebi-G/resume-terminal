/* Added for Resume Terminal, 2026-10-05. SPDX-License-Identifier: Apache-2.0 */
package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.HardwareRenderer;
import android.graphics.PixelFormat;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.briqt.moke.R;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Real hardware display lists: pixels and work reuse, not simulated frame rates. */
@RunWith(AndroidJUnit4.class)
public class TerminalRenderCacheTest {
    private static final int COLUMNS = 50;
    private static final int ROWS = 30;

    private TerminalRenderer renderer() throws Exception {
        android.content.res.Resources res = InstrumentationRegistry.getInstrumentation().getTargetContext().getResources();
        Font primary = new Font.Builder(res, R.font.jetbrains_mono).build();
        Font fallback = new Font.Builder(res, R.font.noto_sans_sc).build();
        Typeface typeface = new Typeface.CustomFallbackBuilder(new FontFamily.Builder(primary).build())
            .addCustomFallback(new FontFamily.Builder(fallback).build()).build();
        return new TerminalRenderer(32, typeface, 1.15f, 0.05f);
    }

    private TerminalEmulator terminal() {
        TerminalOutput out = new TerminalOutput() {
            public void write(byte[] data, int offset, int count) {}
            public void titleChanged(String oldTitle, String newTitle) {}
            public void onCopyTextToClipboard(String text) {}
            public void onPasteTextFromClipboard() {}
            public void onBell() {}
            public void onColorsChanged() {}
        };
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> method.getReturnType() == int.class ? 0 : null);
        TerminalEmulator terminal = new TerminalEmulator(out, COLUMNS, ROWS, 20, 38, 300, client);
        StringBuilder text = new StringBuilder("\u001b[?25l");
        for (int i = 0; i < 100; i++) {
            text.append(i).append(" 中文历史 e\u0301 🙂 ─│ ")
                .append("\u001b[1;3;31m粗斜体\u001b[0m abcdef\r\n");
        }
        append(terminal, text.toString());
        return terminal;
    }

    private void append(TerminalEmulator terminal, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        terminal.append(bytes, bytes.length);
    }

    @Test public void cachedHardwareRowsStayCorrectAcrossScrollEditsColorsAndSelection() throws Exception {
        TerminalEmulator terminal = terminal();
        TerminalRenderer cached = renderer();
        TerminalRenderer direct = renderer();
        try (Offscreen surface = new Offscreen(cached); Offscreen reference = new Offscreen(direct)) {
            for (int top : new int[]{-25, -24, -20, -19}) {
                samePixels(surface, reference, cached, direct, terminal, top, -1, -1, -1, -1);
            }
            assertTrue("overlapping history must reuse recorded rows: " + cached.getRecordedRowCount(),
                cached.getRecordedRowCount() <= 36);
            samePixels(surface, reference, cached, direct, terminal, 0, -1, -1, -1, -1);
            int previous = cached.getRecordedRowCount();
            append(terminal, "\u001b[2;1H更新内容中");
            samePixels(surface, reference, cached, direct, terminal, 0, -1, -1, -1, -1);
            assertEquals("only the edited row needs recording", previous + 1, cached.getRecordedRowCount());
            terminal.getScreen().setOrClearEffect(TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE,
                true, false, true, 0, COLUMNS, 0, 0, 1, COLUMNS);
            samePixels(surface, reference, cached, direct, terminal, 0, -1, -1, -1, -1);
            assertEquals("style-only changes also update the row", previous + 2, cached.getRecordedRowCount());
            terminal.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND] = Color.GREEN;
            samePixels(surface, reference, cached, direct, terminal, 0, -1, -1, -1, -1);
            append(terminal, "\u001b[?5h");
            samePixels(surface, reference, cached, direct, terminal, 0, -1, -1, -1, -1);
            append(terminal, "\u001b[?5l\u001b[?25h\u001b[2;2H");
            samePixels(surface, reference, cached, direct, terminal, 0, 0, 3, 2, 12);
            samePixels(surface, reference, cached, direct, terminal, 0, -1, -1, -1, -1);
        }
    }

    @Test public void repeatedHistoryFramesReuseRowsAndReportRecordingCost() throws Exception {
        TerminalEmulator terminal = terminal();
        TerminalRenderer cached = renderer();
        TerminalRenderer direct = renderer();
        try (Offscreen surface = new Offscreen(cached); Offscreen reference = new Offscreen(direct)) {
            for (int top = -30; top < -10; top++) {
                surface.record(cached, terminal, top, true, -1, -1, -1, -1);
                surface.present();
            }
            int warmed = cached.getRecordedRowCount();
            long[] reused = new long[120];
            long[] rebuilt = new long[120];
            for (int i = 0; i < reused.length; i++) {
                // Move back and forth without discontinuous jumps between cycles.
                int step = i % 40;
                int top = -30 + (step < 20 ? step : 39 - step);
                rebuilt[i] = reference.record(direct, terminal, top, false, -1, -1, -1, -1);
                reference.present();
                reused[i] = surface.record(cached, terminal, top, true, -1, -1, -1, -1);
                surface.present();
            }
            int newRecordings = cached.getRecordedRowCount() - warmed;
            assertTrue("presented scroll frames should rebuild mainly newly revealed rows: " + newRecordings,
                newRecordings <= 160);
            Arrays.sort(reused);
            Arrays.sort(rebuilt);
            Log.i("TerminalRenderCost", "recording_us cached_p50=" + reused[60] / 1000 +
                " cached_p95=" + reused[114] / 1000 + " direct_p50=" + rebuilt[60] / 1000 +
                " direct_p95=" + rebuilt[114] / 1000 + " new_rows_recorded=" + newRecordings +
                " direct_rows=" + ROWS * reused.length);
        }
    }

    private void samePixels(Offscreen surface, Offscreen reference, TerminalRenderer cached, TerminalRenderer direct,
                            TerminalEmulator terminal, int top, int y1, int y2, int x1, int x2) {
        reference.record(direct, terminal, top, false, y1, y2, x1, x2);
        Bitmap expected = reference.capture();
        surface.record(cached, terminal, top, true, y1, y2, x1, x2);
        Bitmap actual = surface.capture();
        assertTrue("cached hardware pixels must match direct drawing at " + top, expected.sameAs(actual));
        expected.recycle();
        actual.recycle();
    }

    private static final class Offscreen implements AutoCloseable {
        final ImageReader reader;
        final HardwareRenderer renderer = new HardwareRenderer();
        final RenderNode root = new RenderNode("Terminal cache verification");
        final int width, height;

        Offscreen(TerminalRenderer terminal) {
            width = (int) Math.ceil(COLUMNS * terminal.mFontWidth);
            height = ROWS * terminal.mFontLineSpacing + 32;
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
            root.setPosition(0, 0, width, height);
            renderer.setSurface(reader.getSurface());
            renderer.setContentRoot(root);
        }

        long record(TerminalRenderer terminalRenderer, TerminalEmulator terminal, int top,
                    boolean cache, int y1, int y2, int x1, int x2) {
            long started = SystemClock.elapsedRealtimeNanos();
            Canvas canvas = root.beginRecording(width, height);
            try {
                canvas.drawColor(terminal.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
                terminalRenderer.render(terminal, canvas, top, y1, y2, x1, x2, cache);
            } finally {
                root.endRecording();
            }
            return SystemClock.elapsedRealtimeNanos() - started;
        }

        Bitmap capture() {
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw();
            try (Image image = reader.acquireNextImage(); HardwareBuffer buffer = image.getHardwareBuffer()) {
                Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB));
                Bitmap copy = hardware.copy(Bitmap.Config.ARGB_8888, false);
                hardware.recycle();
                return copy;
            }
        }

        void present() {
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw();
            try (Image ignored = reader.acquireNextImage()) {
                assertNotNull(ignored);
            }
        }

        @Override public void close() {
            renderer.destroy();
            reader.close();
        }
    }
}
