package com.fukuemon.depwalk.javaanalyzer;

/**
 * Java Analyzer 固有の {@code diagnostic} code (解析継続)。
 * fatal な {@code error} code は {@link JavaErrorCode} を使う。
 */
public enum JavaDiagnosticCode {

    /** 呼び出し先の型が解決できず {@code callEdge} を張れない。 */
    JAVA_UNRESOLVED_SYMBOL("warning"),

    /** 未作成の discovery source directory や external included build を解析 scope から除外した。 */
    JAVA_SOURCE_ROOT_EXCLUDED("warning"),

    /** {@code entrypoints} の method selector に一致する method が見つからない。 */
    JAVA_ENTRYPOINT_NOT_FOUND("warning"),

    /** SootUp が project bytecode を取得・索引化できず、JavaParser の宣言 edge のみで継続した。 */
    JAVA_SOOTUP_UNAVAILABLE("warning"),

    /** javac (Compiler Tree API) が利用できず、既存の JavaParser と救済経路のみで継続した。 */
    JAVA_JAVAC_UNAVAILABLE("warning"),

    /** UTF-8 として読めないソースを、不正なバイトを置き換えて javac の索引に使った。 */
    JAVA_SOURCE_NOT_UTF8("warning"),

    /** Spring Data / MyBatis が実行時に実装を提供するため意図的に解決しない。 */
    JAVA_RUNTIME_PROVIDED("info"),

    /** Qualifier / Primary 適用後も複数の Bean 候補が残った。 */
    JAVA_AMBIGUOUS_CANDIDATE("warning"),

    /** 条件付き Bean の実行時条件を評価せず候補として保持した。 */
    JAVA_CONDITIONAL_BEAN("info"),

    /** {@code publishEvent} の引数型が静的に解決できず、イベント edge を張れない。 */
    JAVA_EVENT_UNRESOLVED("warning"),

    /** callable が静的追跡範囲 (使う位置から見える local / 引数渡し 1 段) の外にあり、invocation edge を張れない。 */
    JAVA_CALLABLE_UNRESOLVED("info");

    private final String severity;

    JavaDiagnosticCode(String severity) {
        this.severity = severity;
    }

    /**
     * Analyzer Protocol に出力する diagnostic code を返す。
     *
     * @return enum 定数名と同じ安定した code
     */
    public String code() {
        return name();
    }

    /**
     * diagnostic の既定 severity を返す。
     *
     * @return {@code info} または {@code warning} (現在の定数はこの 2 種のみを持つ)
     */
    public String severity() {
        return severity;
    }
}
