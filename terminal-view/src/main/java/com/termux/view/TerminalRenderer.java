package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.RenderNode;
import android.os.Build;
import androidx.annotation.RequiresApi;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import android.util.SparseArray;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();
    private final Paint mMeasurePaint;
    // A renderer belongs to one font/size/spacing combination. Bound the cache so
    // long sessions with many distinct Unicode characters cannot grow it indefinitely.
    private final SparseArray<Float> mGlyphMeasures = new SparseArray<>();
    private static final int MAX_GLYPH_MEASURES = 512;
    private HardwareRows mHardwareRows;

    /** Terminal cell width: the monospace glyph advance plus the requested letter spacing. */
    final float mFontWidth;
    private final float mGlyphWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    private final float[] asciiMeasures = new float[127];

    public TerminalRenderer(int textSize, Typeface typeface) {
        this(textSize, typeface, 1f, 0f);
    }

    /**
     * moke 扩展：额外的行距倍数 [lineSpacingMul]（1.0=字体自然行距）与字间距 [letterSpacingEm]（em，0=正常）。
     * 字距同时进入网格宽度，保证文字、光标、选区与远端列数使用同一几何尺寸。
     */
    public TerminalRenderer(int textSize, Typeface typeface, float lineSpacingMul, float letterSpacingEm) {
        mTextSize = textSize;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);
        mTextPaint.setLetterSpacing(letterSpacingEm);
        // Drawing changes bold/italic flags on mTextPaint; grid measurements must
        // not inherit the style of the previously drawn run or frame.
        mMeasurePaint = new Paint(mTextPaint);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing() * lineSpacingMul);
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        // Android excludes letter spacing from a single glyph's measured advance.
        // Measuring only X used to leave the grid unchanged while longer runs spread out.
        mGlyphWidth = mTextPaint.measureText("X");
        mFontWidth = Math.max(1f, mGlyphWidth + textSize * letterSpacingEm);

        StringBuilder sb = new StringBuilder(" ");
        for (int i = 0; i < asciiMeasures.length; i++) {
            sb.setCharAt(0, (char) i);
            asciiMeasures[i] = mTextPaint.measureText(sb, 0, 1);
        }
    }

    /** Render the terminal to a canvas with at a specified row scroll, and an optional rectangular selection. */
    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        render(mEmulator, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2, true);
    }

    public final void render(TerminalEmulator emulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2, int rows) {
        render(emulator, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2, true, rows);
    }

    // The direct path also serves software canvases and Android versions before API 29.
    void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                int selectionY1, int selectionY2, int selectionX1, int selectionX2, boolean cacheRows) {
        render(mEmulator, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2, cacheRows, mEmulator.mRows);
    }

    private void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                        int selectionY1, int selectionY2, int selectionX1, int selectionX2, boolean cacheRows, int rows) {
        final boolean reverseVideo = mEmulator.isReverseVideo();
        final int endRow = Math.min(mEmulator.mRows, topRow + rows);
        final int columns = mEmulator.mColumns;
        final int cursorCol = mEmulator.getCursorCol();
        final int cursorRow = mEmulator.getCursorRow();
        final boolean cursorVisible = mEmulator.shouldCursorBeVisible();
        final TerminalBuffer screen = mEmulator.getScreen();
        final int[] palette = mEmulator.mColors.mCurrentColors;
        final int cursorShape = mEmulator.getCursorStyle();

        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        final boolean hardwareRows = cacheRows && Build.VERSION.SDK_INT >= 29 && canvas.isHardwareAccelerated();
        final int pixelWidth = (int) Math.ceil(columns * mFontWidth);
        if (hardwareRows) {
            if (mHardwareRows == null) mHardwareRows = new HardwareRows();
            mHardwareRows.prepare(palette, reverseVideo);
        }
        float heightOffset = mFontLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : mEmulator.mColumns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            if (hardwareRows && cursorX < 0 && selx1 < 0 && selx2 < 0) {
                mHardwareRows.draw(this, lineObject, canvas, palette, columns, pixelWidth,
                    (row - topRow) * mFontLineSpacing, reverseVideo);
            } else {
                drawRow(lineObject, canvas, palette, columns, heightOffset, cursorX,
                    cursorShape, selx1, selx2, reverseVideo);
            }
        }
    }

    private void drawRow(TerminalRow lineObject, Canvas canvas, int[] palette, int columns,
                         float heightOffset, int cursorX, int cursorShape,
                         int selx1, int selx2, boolean reverseVideo) {
        final char[] line = lineObject.mText;
        final int charsUsedInLine = lineObject.getSpaceUsed();

        long lastRunStyle = 0;
        boolean lastRunInsideCursor = false;
        boolean lastRunInsideSelection = false;
        int lastRunStartColumn = -1;
        int lastRunStartIndex = 0;
        boolean lastRunFontWidthMismatch = false;
        int currentCharIndex = 0;

        for (int column = 0; column < columns; ) {
            final char charAtIndex = line[currentCharIndex];
            final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
            final int charsForCodePoint = charIsHighsurrogate ? 2 : 1;
            final int codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
            final int codePointWcWidth = WcWidth.width(codePoint);
            final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
            final boolean insideSelection = column >= selx1 && column <= selx2;
            final long style = lineObject.getStyle(column);

            // Check if the measured text width for this code point is not the same as that expected by wcwidth().
            // This could happen for some fonts which are not truly monospace, or for more exotic characters such as
            // smileys which android font renders as wide.
            // Isolate mismatches so each glyph can be fitted to the cells wcwidth() expects.
            final float measuredCodePointWidth = (codePoint < asciiMeasures.length) ? asciiMeasures[codePoint] :
                measureGlyph(codePoint, line, currentCharIndex, charsForCodePoint, mMeasurePaint, 0);
            final boolean fontWidthMismatch = Math.abs(measuredCodePointWidth / mGlyphWidth - codePointWcWidth) > 0.01
                || TerminalBoxDrawing.supports(codePoint);

            if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || fontWidthMismatch || lastRunFontWidthMismatch) {
                if (column == 0) {
                    // Skip first column as there is nothing to draw, just record the current style.
                } else {
                    final int columnWidthSinceLastRun = column - lastRunStartColumn;
                    final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                    int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
                    boolean invertCursorTextColor = false;
                    if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                        invertCursorTextColor = true;
                    }
                    drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                        lastRunStartIndex, charsSinceLastRun,
                        cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
                }
                lastRunStyle = style;
                lastRunInsideCursor = insideCursor;
                lastRunInsideSelection = insideSelection;
                lastRunStartColumn = column;
                lastRunStartIndex = currentCharIndex;
                lastRunFontWidthMismatch = fontWidthMismatch;
            }
            column += codePointWcWidth;
            currentCharIndex += charsForCodePoint;
            while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex) <= 0) {
                // Eat combining chars so that they are treated as part of the last non-combining code point,
                // instead of e.g. being considered inside the cursor in the next run.
                currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
            }
        }

        final int columnWidthSinceLastRun = columns - lastRunStartColumn;
        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
        int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
        boolean invertCursorTextColor = false;
        if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
            invertCursorTextColor = true;
        }
        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
            cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
    }

    @RequiresApi(29)
    private static final class HardwareRows {
        // A few viewports of history, not the full scrollback. Cache font/layout
        // instructions rather than allocating a bitmap for every terminal row.
        private static final int MAX_ROWS = 192;
        private final LinkedHashMap<TerminalRow, CachedRow> rows = new LinkedHashMap<>(MAX_ROWS, 0.75f, true);
        private int[] palette;
        private boolean reverseVideo;
        int recordings;

        void prepare(int[] currentPalette, boolean currentReverse) {
            if (!Arrays.equals(palette, currentPalette) || reverseVideo != currentReverse) {
                for (CachedRow row : rows.values()) row.node.discardDisplayList();
                rows.clear();
                palette = currentPalette.clone();
                reverseVideo = currentReverse;
            }
        }

        void draw(TerminalRenderer renderer, TerminalRow line, Canvas canvas, int[] palette,
                  int columns, int width, int y, boolean reverse) {
            CachedRow row = rows.get(line);
            if (row == null) {
                if (rows.size() == MAX_ROWS) {
                    Map.Entry<TerminalRow, CachedRow> oldest = rows.entrySet().iterator().next();
                    oldest.getValue().node.discardDisplayList();
                    rows.remove(oldest.getKey());
                }
                row = new CachedRow();
                rows.put(line, row);
            }
            // Sub-row scrolling translates the parent canvas. Keep unchanged row
            // positions out of JNI during those frames and IME viewport animation.
            if (row.width != width || row.y != y) {
                row.node.setPosition(0, y, width, y + renderer.mFontLineSpacing);
                row.width = width;
                row.y = y;
            }
            if (row.version != line.getContentVersion() || !row.node.hasDisplayList()) {
                Canvas recording = row.node.beginRecording(width, renderer.mFontLineSpacing);
                try {
                    renderer.drawRow(line, recording, palette, columns,
                        renderer.mFontLineSpacingAndAscent + renderer.mFontLineSpacing,
                        -1, 0, -1, -1, reverse);
                } finally {
                    row.node.endRecording();
                }
                row.version = line.getContentVersion();
                recordings++;
            }
            canvas.drawRenderNode(row.node);
        }

        private static final class CachedRow {
            final RenderNode node = new RenderNode("Terminal row");
            long version = -1;
            int width = -1, y;
            CachedRow() {
                // Font ascent/descent and italic overhang may cross the cell bounds.
                node.setClipToBounds(false);
            }
        }
    }

    int getRecordedRowCount() {
        return mHardwareRows == null ? 0 : mHardwareRows.recordings;
    }

    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        float left = startColumn * mFontWidth;
        float right = left + runWidthColumns * mFontWidth;

        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            // Only draw non-default background.
            mTextPaint.setColor(backColor);
            canvas.drawRect(left, y - mFontLineSpacingAndAscent + mFontAscent, right, y, mTextPaint);
        }

        if (cursor != 0) {
            mTextPaint.setColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            float cursorRight = right;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) cursorRight = left + (right - left) / 4f;
            canvas.drawRect(left, y - cursorHeight, cursorRight, y, mTextPaint);
        }

        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            if (dim) {
                int red = (0xFF & (foreColor >> 16));
                int green = (0xFF & (foreColor >> 8));
                int blue = (0xFF & foreColor);
                // Dim color handling used by libvte which in turn took it from xterm
                // (https://bug735245.bugzilla-attachments.gnome.org/attachment.cgi?id=284267):
                red = red * 2 / 3;
                green = green * 2 / 3;
                blue = blue * 2 / 3;
                foreColor = 0xFF000000 + (red << 16) + (green << 8) + blue;
            }

            mTextPaint.setFakeBoldText(bold);
            mTextPaint.setUnderlineText(underline);
            mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
            mTextPaint.setStrikeThruText(strikeThrough);
            mTextPaint.setColor(foreColor);

            if (runWidthChars == 1 && TerminalBoxDrawing.supports(text[startCharIndex])) {
                TerminalBoxDrawing.draw(canvas, mTextPaint, text[startCharIndex], left,
                    y - mFontLineSpacing, right, y, mTextSize, bold);
            } else {
                // Keep narrow CJK/fallback glyphs at their natural proportions, centered
                // in their cells. Only oversized glyphs need shrinking to preserve columns.
                // Measure the complete run so letter spacing and combining marks agree
                // with Android's shaping rather than a sum of individual advances.
                // Isolated CJK/emoji glyphs occur frequently in terminal runs. Reuse
                // their advances on keyboard/cursor redraws, including bold/italic.
                // Whole runs and combining sequences still use Android's shaping.
                boolean singleGlyph = runWidthChars == 1 || (runWidthChars == 2 &&
                    Character.isSurrogatePair(text[startCharIndex], text[startCharIndex + 1]));
                int codePoint = Character.codePointAt(text, startCharIndex, startCharIndex + runWidthChars);
                float textWidth = singleGlyph && codePoint >= asciiMeasures.length ?
                    measureGlyph(codePoint, text, startCharIndex, runWidthChars, mTextPaint,
                        (bold ? 1 : 0) | (italic ? 2 : 0)) :
                    mTextPaint.measureText(text, startCharIndex, runWidthChars);
                float cellWidth = right - left;
                float scale = textWidth > cellWidth && textWidth > 0f ? cellWidth / textWidth : 1f;
                float textLeft = left + (cellWidth - textWidth * scale) / 2f;
                canvas.save();
                canvas.translate(textLeft, y - mFontLineSpacingAndAscent);
                canvas.scale(scale, 1f);
                canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex,
                    runWidthChars, 0f, 0f, false, mTextPaint);
                canvas.restore();
            }
        }
    }

    private float measureGlyph(int codePoint, char[] text, int start, int count, Paint paint, int style) {
        int key = (codePoint << 2) | style;
        Float cached = mGlyphMeasures.get(key);
        if (cached != null) return cached;
        float width = paint.measureText(text, start, count);
        if (mGlyphMeasures.size() >= MAX_GLYPH_MEASURES) mGlyphMeasures.clear();
        mGlyphMeasures.put(key, width);
        return width;
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
