package com.fukuemon.depwalk.javaanalyzer.analysis.completeness;

import com.fukuemon.depwalk.javaanalyzer.protocol.FailureDetail;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全 resolver と bytecode 救済の完了後も primary diagnostic が残った request の
 * fatal 化。
 * 全未解決 call の自己完結な detail と
 * 集計 metadata を保持し、{@code JAVA_INCOMPLETE_ANALYSIS} の error record へ
 * 変換される。
 */
public class IncompleteAnalysisException extends Exception {

    private final transient List<FailureDetail> details;
    private final transient Map<String, Object> metadata;

    /**
     * @param details 未解決 call の自己完結な detail (1 件以上)
     * @param metadata {@code error.details.metadata} へ出す集計値
     * @throws IllegalStateException {@code details} が空の場合
     */
    public IncompleteAnalysisException(String message, List<FailureDetail> details, Map<String, Object> metadata) {
        super(message);
        if (details.isEmpty()) {
            throw new IllegalStateException("JAVA_INCOMPLETE_ANALYSIS requires at least one failure detail");
        }
        this.details = List.copyOf(details);
        this.metadata = Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /** 変更不可 copy。 */
    public List<FailureDetail> details() {
        return details;
    }

    /** 変更不可 copy。 */
    public Map<String, Object> metadata() {
        return metadata;
    }

    /**
     * 既存の {@code details} と {@code metadata} を保ったまま、失敗の案内文を末尾へ追加した
     * 新しい例外を返す。案内が空のときは自身を返す。
     *
     * @param hints 追加する案内文の一覧
     * @return 案内文を末尾へ足した例外
     */
    public IncompleteAnalysisException withHints(List<String> hints) {
        if (hints == null || hints.isEmpty()) {
            return this;
        }
        return new IncompleteAnalysisException(
                getMessage() + "\n" + String.join("\n", hints),
                details,
                metadata);
    }
}
