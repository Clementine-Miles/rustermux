package com.termux.terminal;

import java.util.Arrays;
import java.util.List;

/** One bounded, immutable view of the active terminal buffer. */
public record TerminalViewport(
    String sessionId,
    long generation,
    int topRow,
    int columns,
    int screenRows,
    int historyRows,
    int cellWidthPixels,
    int cellHeightPixels,
    boolean alternateScreen,
    boolean reverseVideo,
    Cursor cursor,
    List<Integer> palette,
    int selectionColor,
    List<Row> rows,
    List<SixelImage> images
) {
    public TerminalViewport {
        palette = List.copyOf(palette);
        rows = List.copyOf(rows);
        images = List.copyOf(images);
    }

    /** Coordinates are relative to the live screen, even when the viewport is scrolled. */
    public record Cursor(int column, int row, int style, boolean visible) {}

    /** An image ID is scoped to the matching session and buffer. The snapshot owns no pixels. */
    public record SixelImage(int id, int widthPixels, int heightPixels, int tileWidthPixels, int tileHeightPixels) {}

    public static final class Row {
        private final String text;
        private final boolean wrapped;
        private final long[] styles;
        private final int[] columnOffsets;

        Row(String text, boolean wrapped, long[] styles) {
            this.text = text;
            this.wrapped = wrapped;
            this.styles = styles.clone();
            this.columnOffsets = columnOffsets(text, styles.length);
        }

        static Row blank(int columns) {
            long[] styles = new long[columns];
            Arrays.fill(styles, TextStyle.NORMAL);
            return new Row(" ".repeat(columns), false, styles);
        }

        public String text() {
            return text;
        }

        public boolean wrapped() {
            return wrapped;
        }

        public long styleAt(int column) {
            return styles[column];
        }

        /** Copy style values when consuming the entire row. Sixel cells use the tagged TextStyle format. */
        public long[] styles() {
            return styles.clone();
        }

        /** UTF-16 glyph start. A wide glyph's continuation column has the same offset. */
        public int textOffset(int column) {
            return columnOffsets[column];
        }

        private static int[] columnOffsets(String text, int columns) {
            int[] offsets = new int[columns + 1];
            int column = 0;
            int index = 0;
            while (index < text.length() && column < columns) {
                int start = index;
                int codePoint = text.codePointAt(index);
                index += Character.charCount(codePoint);
                int width = Math.max(1, WcWidth.width(codePoint));
                while (index < text.length()) {
                    int combining = text.codePointAt(index);
                    if (WcWidth.width(combining) > 0) break;
                    index += Character.charCount(combining);
                }
                for (int col = 0; col < width && column < columns; col++) offsets[column++] = start;
            }
            Arrays.fill(offsets, column, offsets.length, text.length());
            return offsets;
        }
    }
}
