package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import java.util.Arrays;

/**
 * ソース文字列の文字オフセット (0-based) を JavaParser と同じ 1 始まりの {@code (line, column)} へ変換する。
 *
 * <p>javac の {@code LineMap} はタブ文字を 8 桁展開するため、タブを 1 文字として数える JavaParser の
 * {@code Position} と列番号がずれる。本クラスは生テキストの改行位置だけを記録し、LF・CRLF・CR の
 * いずれでもタブを展開せずに列番号を算出する。
 */
final class SourceLineMap {

    /** 1 始まりの行・列位置。 */
    record Position(int line, int column) {
    }

    private final int[] lineStarts;

    private SourceLineMap(int[] lineStarts) {
        this.lineStarts = lineStarts;
    }

    /** 元のソース文字列から行開始オフセット表を作る。 */
    static SourceLineMap of(String text) {
        int lineCount = 1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                lineCount++;
            } else if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                lineCount++;
            }
        }
        int[] starts = new int[lineCount];
        int index = 0;
        starts[index++] = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                starts[index++] = i + 1;
            } else if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                starts[index++] = i + 1;
            }
        }
        return new SourceLineMap(starts);
    }

    /**
     * 文字オフセット (0-based) に対応する 1 始まりの {@link Position} を返す。
     * 範囲外のオフセットは先頭または末尾へ丸める。
     */
    Position positionAt(int offset) {
        int clamped = Math.max(0, offset);
        int found = Arrays.binarySearch(lineStarts, clamped);
        int lineIndex = found >= 0 ? found : -found - 2;
        if (lineIndex < 0) {
            lineIndex = 0;
        }
        return new Position(lineIndex + 1, clamped - lineStarts[lineIndex] + 1);
    }
}
