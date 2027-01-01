package com.fukuemon.depwalk.javaanalyzer.analysis.context;

/**
 * 1 つの source file だけを parse するか走査している間の {@link StackOverflowError}。
 * 原因の file が確かに分かる場合にだけ使う。
 */
public final class SourceStackOverflowError extends StackOverflowError {

    /** workspace からの相対 path。 */
    private final String sourcePath;

    /**
     * 原因の file と元の error を持つ error を生成する。
     *
     * @param sourcePath workspace からの相対 path
     * @param cause 元の error
     */
    public SourceStackOverflowError(String sourcePath, StackOverflowError cause) {
        initCause(cause);
        this.sourcePath = sourcePath;
    }

    /**
     * 原因の file の path を返す。
     *
     * @return workspace からの相対 path
     */
    public String sourcePath() {
        return sourcePath;
    }
}
