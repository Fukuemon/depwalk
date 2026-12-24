# Analyzer が error の record を出さずに異常終了したとき、Core は stderr の OutOfMemoryError から heap の不足を案内する

## Context

Analyzer の process SPI の ADR は、Core と Analyzer を Protocol だけで結合し、Core は Analyzer の内部と言語のランタイムを知らない、と決めた。  
起動コマンドの解決の ADR は、Core は `java`、jar、JVM の存在を知らない、と決めた。  
language の値の追加の ADR は、2 つ目以降の言語の Analyzer を足すときに、Core の変更を `language` の値の追加に限る、と決めた。

- ADR: [Core と Analyzer を別プロセスにし、JSONL over STDIN/STDOUT の process SPI で結合する](analyzer-protocol-jsonl-spi.md)
- ADR: [Analyzer の起動コマンドを、Core が解釈しない言語非依存の文字列として解決する](analyzer-command-resolution.md)
- ADR: [2 つ目以降の言語の Analyzer を足すとき、Core の変更を protocol の許す language の値の追加に限る](limit-core-change-to-language-value.md)

大きな workspace を解析すると、Java Analyzer の JVM が heap を使い切り、`java.lang.OutOfMemoryError` で止まることがある。  
heap を使い切った JVM は、`error` の record を書き出す前に終了することがある。  
このとき Core が受け取るのは、0 でない終了コードと、`OutOfMemoryError` を含む stderr だけである。

Core の ACL（`core/internal/protocol`）は今、次の 3 つがそろったときに heap の不足と判定する。

- Analyzer の終了コードが 0 でない。
- 正しい `error` の record がない。
- stderr に `java.lang.OutOfMemoryError` を含む。

判定したときは、`--analyzer-cmd` の java の起動に `-Xmx` を足すか増やすよう案内する。  
この stderr の確認は Analyzer の process SPI の ADR と起動コマンドの解決の ADR の原則の例外であり、決定として残す必要がある。

## Decision

Core は、上の 3 つの条件がそろったときに限り、Analyzer の stderr から `java.lang.OutOfMemoryError` を探し、heap の不足を案内する。  
stderr の確認は、終了した後のエラーの表示だけに使い、解析の結果の解釈と graph の構築には使わない。  
終了コードは、ほかの Analyzer の異常終了と同じく 1 にする。

stderr の確認は Analyzer の process SPI の ADR と起動コマンドの解決の ADR が決めた「Core は言語のランタイムを知らない」という原則の例外である。

例外にする理由は次の 2 つ。

- heap の不足は、Java Analyzer を大きな workspace に使うときに最も多い失敗で、利用者が自分で直せる。
- heap を使い切った JVM は自分で `error` の record を出せないことがあるので、Analyzer の側だけでは案内を出せない。

2 つ目以降の言語の Analyzer を足すときは、その言語のランタイムに固有の確認を Core に足さない。  
language の値の追加の ADR のとおり、Core の変更は `language` の値の追加に限り、その Analyzer の失敗は `error` の record で報告する。

## Considered Options

| 選択肢                                                                         | 強み                                              | 弱み                                                                                                 |
| ------------------------------------------------------------------------------ | ------------------------------------------------- | ---------------------------------------------------------------------------------------------------- |
| **採用:** Core が stderr を確認し、条件がそろったときだけ案内する              | 利用者が heap の不足にすぐ気づき、直し方が分かる  | Core に Java のランタイムの名前が 1 つ入る                                                           |
| Analyzer の側で heap の使用量を見積もり、使い切る前に `error` の record を出す | Core を言語のランタイムから切り離したままにできる | 見積もりは外れうる                                                                                   |
| JVM の起動の仕組みで heap の不足を報告する                                     | Core を言語のランタイムから切り離したままにできる | 起動のコマンドの形を Analyzer の側で決めることになる                                                 |
| Analyzer の側で `OutOfMemoryError` を捕捉して `error` の record にする         | Core を言語のランタイムから切り離したままにできる | 失敗した後に record を出力する処理はメモリの確保を伴うため、成功する保証がない。best effort に留まる |
| 案内を出さない                                                                 | 原則に例外を作らない                              | 利用者は Analyzer の stderr を読んで原因を探す                                                       |

## Consequences

### Positive

- heap の不足で止まったとき、利用者は `-Xmx` を足せばよいと分かる。
- stderr の確認はエラーの表示に限るので、解析の結果は stderr の内容に左右されない。

### Negative

- Core に、Java のランタイムの例外の名前が 1 つ入る。
- 案内の文（JVM の `-Xmx` と java の起動のコマンド）も Core の analyze に入る。
- JVM が例外の名前を変えると、案内が出なくなる。そのときも、終了コードと Analyzer の stderr は今までどおり利用者に届く。
