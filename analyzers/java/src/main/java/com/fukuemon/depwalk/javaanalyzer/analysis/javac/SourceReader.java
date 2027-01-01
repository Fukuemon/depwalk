package com.fukuemon.depwalk.javaanalyzer.analysis.javac;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * javac の索引に使うソースを読む。UTF-8 として読めないファイルは、不正なバイトを U+FFFD に置き換えて読み、
 * 置き換えたファイルを記録する。
 */
final class SourceReader {

    private final Map<Path, Set<Path>> replaced = new HashMap<>();

    /**
     * {@code real} を読む。置き換えて読んだときは、{@code listed} を {@code real} の path の 1 つとして記録する。
     *
     * @param real 実体の path
     * @param listed 呼び出し元がファイルを見つけた path
     * @throws IOException 文字コード以外の理由で読めない場合
     */
    String read(Path real, Path listed) throws IOException {
        try {
            return Files.readString(real, StandardCharsets.UTF_8);
        } catch (CharacterCodingException e) {
            // constraint: JavaParser は不正なバイトを U+FFFD に置き換えて読むので、呼び出しの位置を合わせるには同じ置き換えが要る。
            String text = new String(Files.readAllBytes(real), StandardCharsets.UTF_8);
            replaced.computeIfAbsent(real, key -> new LinkedHashSet<>()).add(listed);
            return text;
        }
    }

    /** 置き換えて読んだファイルを返す。key は実体の path、値は読んだときの path。 */
    Map<Path, Set<Path>> replaced() {
        return replaced;
    }
}
