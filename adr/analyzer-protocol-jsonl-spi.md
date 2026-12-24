# Core と Analyzer を別プロセスにし、JSONL over STDIN/STDOUT の process SPI で結合する

## Context

depwalk は Core を言語非依存に保ち、言語ごとの差異を独立プロセスの Analyzer に閉じ込める。  
Phase1 は Java Analyzer を対象にするが、将来 Kotlin / TypeScript / Vue / Go の Analyzer を追加しても Core を変更しないことを成功条件にする。

Core が Analyzer の内部ライブラリや言語ランタイムに依存すると、Analyzer を追加するたびに Core の build / runtime / release の境界が膨らむ。  
Core と Analyzer の結合点を protocol に限定する必要がある。

## Decision

Core と Analyzer は別プロセスとし、Analyzer SPI は JSONL over STDIN/STDOUT を共通の protocol とする。

Core は Analyzer の内部と言語のランタイムを知らず、Analyzer を足しても Core を変更しない。  
例外は 2 つ目以降の言語の Analyzer を足すときの [`language` の値の追加](limit-core-change-to-language-value.md)と、異常終了のときの [heap の不足の案内](oom-hint-from-analyzer-stderr.md)だけとする。

### プロセスと入出力

- Core は 1 `analysisRequest` ごとに Analyzer process を 1 つ起動する。
- Core は Analyzer の stdin へ `analysisRequest` record を 1 件送信し、その後 stdin を close する。
- Analyzer は stdout へ `methodSymbol` / `callEdge` / `diagnostic` / `error` record を JSONL で逐次出力する。
- stderr は人間が読むログとし、Core は protocol record として parse しない。
- exit code `0` は成功、非ゼロは fatal failure とする。

### schemaVersion と互換性の判定

- 全 record の `schemaVersion` は protocol 全体の major version を表す。
  - Phase1 は `"1"` とする。
- record の受信者は未対応の major version を拒否する。
- record の受信者は対応済みの major version の record で最上位にある未知の field を無視する。
- Core は次の object の中の未知の field を invalid record として拒否する。
  - `sourceLocation`
  - `callSite`
  - `details[]` の各要素と、その要素の `sourceLocation`
- field 名の大文字と小文字だけが違う key も、Core は未知の field として拒否する。
  - 入れ子の object で未知の field を無視すると、Analyzer の field 名の誤りを Core が成功として扱うため。
  - Go の `encoding/json` は、struct への decode で key と field 名の大文字と小文字を区別しない。
    出典: [encoding/json の Unmarshal](https://pkg.go.dev/encoding/json#Unmarshal)
- `metadata` の中身は opaque な値なので、Core は中の field を確認しない。
- `analysisRequest` の受信者である Analyzer は、入れ子の object の中の未知の field も無視する。
- `entrypoints[]` は `analysisRequest` にだけある field で、Core は受信者にならない。
  - Core の parser は `entrypoints[]` の各要素の未知の field も拒否する。これは Core 自身の検証のためであり、互換性の規則には含めない。
- record の最上位への任意の field の追加と、`metadata` の中への追加は、互換変更とする。
- `sourceLocation`、`callSite`、`details[]` への field の追加は breaking change とし、major version を上げる。
- 必須 field の追加と削除、field の型変更、field の意味論変更、record type の削除は breaking change とする。

### streaming と成功結果の公開単位

JSONL の transport streaming と、request 単位での成功結果の公開を分離する。

- Analyzer は graph の全件を buffer せず、stdout へ逐次出力する。
- Core は valid な graph record を受け取った時点で graph の値型へ変換し、request 専用の非公開 staging Graph へ 1-pass で登録する。
  - wire DTO の全件は保持しない。
- exit code `0`、fatal なし、stream 全体の参照完全性の 3 つを満たした場合だけ、Graph と diagnostic を公開する。
- valid な `error` record、非ゼロ exit code、stdout の parse / schema error は、それ以前の graph record と diagnostic をすべて無効にする。
  - fatal な stream には参照完全性を要求せず、staging Graph を破棄する。
- request が fatal でも観測可能にする情報は、Protocol 共通の `error.details` へ正規化する。
  - Core と CLI は Analyzer 固有の code で分岐せず、汎用の表示に留める。

Protocol と Model の具体的な schema は、この ADR では定めない。  
record type ごとの field の定義と互換性の規則は、Analyzer Protocol の Design Doc が持つ。  
Analyzer Protocol / SPI: [core/internal/protocol/DesignDoc.md](../core/internal/protocol/DesignDoc.md)

## Considered Options

| 選択肢                                                                                        | 強み                                                                                                                                   | 弱み                                                                                                                 |
| --------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------- |
| **採用:** 別プロセスにし、JSONL over STDIN/STDOUT で結合する。Phase1 は 1 request = 1 process | Core は Analyzer の内部ライブラリや言語ランタイムを知らずに済む。JSONL はテキストで観測でき、debug と contract test の入力に使いやすい | process 起動と IPC の overhead が発生する。timeout、stderr 上限、record サイズ上限などの runtime config が要る       |
| Analyzer を Core にライブラリとして組み込む                                                   | —                                                                                                                                      | Analyzer ごとの言語ランタイム依存が Core に混在し、将来の Analyzer 追加で Core の変更が必要になる                    |
| Core と Analyzer を同一プロセスにする                                                         | 初期実装は単純になる                                                                                                                   | TypeScript / Vue / Go など異なる runtime の Analyzer を追加しづらい                                                  |
| capability handshake / session reuse / incremental analysis を Phase1 の protocol に含める    | —                                                                                                                                      | Analyzer の実装と contract test が複雑になる。Phase1 は 1 request = 1 process に限定し、必要性を測定した後に拡張する |

### 未知の field の扱い

| 選択肢                                                                                             | 強み                                                                                                                               | 弱み                                                                                                      |
| -------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------- |
| **採用:** record の最上位の未知の field は無視し、入れ子の object の未知の field は invalid にする | 入れ子の object の field 名の誤りを、Core が invalid record として検出する。record の最上位への任意の field の追加は互換のまま残る | 入れ子の object に任意の field を足すときも、major version を上げる                                       |
| 入れ子の object でも未知の field を無視する                                                        | 入れ子の object への任意の field の追加が互換の変更になる                                                                          | `encoding/json` が大文字と小文字を区別しないので、`Path` を `path` として受け付け、誤った出力が成功になる |
| 入れ子の object でも、完全に一致する key だけを取り出し、残りを無視する                            | 大文字と小文字だけが違う key を、既知の field として受け付けない。入れ子の object への任意の field の追加が互換の変更になる        | 任意の field の名前の誤り（`startcolumn` など）を利用者に伝えずに捨て、位置の情報が欠けたまま成功になる   |

## Consequences

### Positive

- Core は Analyzer の内部ライブラリや言語ランタイムを知らずに済む。
- 新しい Analyzer を追加しても、Core の内部実装の差分を避けやすい。
- JSONL はテキストで観測でき、debug と contract test の入力に使いやすい。
- stdout の streaming により、大規模な解析結果を一括で読み込まずに処理できる。
- streaming のメモリ特性を保ったまま、利用者へ部分 Graph を成功結果として渡さずに済む。

### Negative

- process 起動と IPC の overhead が発生する。
- Analyzer process の timeout、stderr 上限、record サイズ上限などの runtime config が必要になる。
- session reuse と incremental analysis を初期の protocol に含めないため、短時間に多数の request を投げる用途では後続の拡張が必要になる可能性がある。
- 入れ子の object に任意の field を足すときも、major version を上げる必要がある。
- record の最上位にある任意の field に名前の誤りがあると、未知の field として無視されるため、Core は検出できない。
