package com.fukuemon.depwalk.javaanalyzer;

/**
 * Java Analyzer 固有の {@code error} code (fatal / 非ゼロ exit)。
 * 解析を継続できる問題の code は {@link JavaDiagnosticCode} が持つ。
 */
public enum JavaErrorCode {

    /** 明示の sourceRoots の analysisRequest で、metadata に classpath の key が無い。 */
    JAVA_MISSING_CLASSPATH,

    /** classpath に指定された jar / classes dir が存在しない・読めない。 */
    JAVA_MISSING_JAR,

    /** analysisRequest が Java Analyzer として処理できない (未対応 language 等)。 */
    JAVA_INVALID_REQUEST,

    /**
     * Gradle build model の自動 discovery に失敗した (対応範囲外 version、
     * provider 非互換、daemon JVM 非互換、model 取得失敗)。安定 reason は
     * {@code DiscoveryFailure.Category} が持つ。
     */
    JAVA_GRADLE_MODEL_ERROR,

    /** source root の構成が不正 (workspace 外、非 directory、包含関係、context 重複所有等)。 */
    JAVA_INVALID_SOURCE_ROOTS,

    /** 有効な source root が 1 件も残らなかった。 */
    JAVA_NO_SOURCE_ROOTS,

    /**
     * 解析 scope 内の source file を設定済み language level で parse できなかった。
     * graph record 出力前の pre-flight で request 全体を fatal にする
     * (継続 diagnostic ではない)。
     */
    JAVA_PARSE_ERROR,

    /**
     * 全 resolver と bytecode 救済の完了後も scope 内 call が edge / 明示除外へ
     * 確定せず primary diagnostic に残った。
     * 全未解決 call は {@code error.details} で観測可能にする。
     */
    JAVA_INCOMPLETE_ANALYSIS,

    /**
     * 式か構文の入れ子が深く、解析の thread の stack が足りない。
     * {@code allowIncompleteAnalysis} の指定に関係なく fatal にする。
     */
    JAVA_STACK_OVERFLOW,

    /** 上記以外の継続不能な内部エラー。 */
    JAVA_INTERNAL_ERROR;

    /**
     * Analyzer Protocol に出力する fatal error code を返す。
     *
     * @return enum 定数名と同じ安定した code
     */
    public String code() {
        return name();
    }
}
