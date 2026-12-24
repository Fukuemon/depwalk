# framework 由来の暗黙の呼び出しを、Protocol の schema を変えずに metadata で表す

## Context

変更の影響の調査は、edge が 1 本欠けると答えが間違う。  
それに対して、framework が実行時に起動する暗黙の呼び出しは、そのままでは edge にならない。  
実環境の検証用のプロジェクト（Gradle の multi-project、7 つの project、call site が 52,411 件）を測り、次の 3 つが分かった。

1. アノテーション駆動の entry point を、未解決と区別できない。
2. イベントの publish から listener への伝播が途切れる。
3. 値として渡した callable の invocation がつながらない。

動的な呼び出しの完全な追跡は範囲に含めない。

- ADR: [解決できない呼び出しが残る解析は部分の Graph を成功にせず、候補と未解決理由を観測可能にする](fail-on-incomplete-analysis.md)

Java Analyzer は listener と publish の引数を raw type の一致で突合する。

- listener の索引は、listener の parameter の型を erasure した raw type で引けるようにする。
- `publishEvent` の call site では、引数の静的な型とその祖先の raw type で、索引から listener を引く。
- 出典: [EventListenerIndex.java の accept](https://github.com/Fukuemon/depwalk/blob/8e5f43e8bb2fb2ea267bd5eeb27d691cfc255333/analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/spring/EventListenerIndex.java#L54-L85)
- 出典: [EventEdgeEmitter.java の emit](https://github.com/Fukuemon/depwalk/blob/8e5f43e8bb2fb2ea267bd5eeb27d691cfc255333/analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/graph/EventEdgeEmitter.java#L74-L141)

Spring は generics を使うイベントでは、型引数まで見て listener を選ぶ。  
出典: [Spring Framework の Standard and Custom Events](https://docs.spring.io/spring-framework/reference/core/beans/context-introduction.html)

listener の parameter の型が型変数か、型引数の付いた型のとき、raw type で突合すると、実行時に呼ばれない listener にも一致しうる。  
この listener への edge を確定として出すと、利用者は実行されない listener を確定の callee と読み違える。

## Decision

### 1. Protocol の表現は、opaque な metadata と `JAVA_` の diagnostic code で閉じ、schema を変えない

### 2. entry point の分類は edge を作らず、終端の根拠だけを付ける

擬似の caller の node は合成せず、runtime-provided のマーカーの既存の設計を踏襲する。

### 3. イベントの edge は、broadcast の意味論の専用の規則で表す

- 曖昧とみなす listener は、次の 2 つにする。
  - 条件つきの listener
  - generics で過剰に一致しうる listener。listener の parameter の型が型変数か、型引数の付いた型のものを指す。
- どちらにも当たらない listener への edge は、複数でもどれも確定（`resolution: unique`）にする。
- 曖昧な listener への edge は `resolution: ambiguous` にする。
  - 条件のある listener への edge には、`conditional` と `conditionTypes` を付ける。
  - generics による過剰な一致は実行時の条件ではないため、条件がなければ `conditional` と `conditionTypes` を付けない。
- Spring DI の「複数の候補は曖昧」という規則は、意味論が違うため流用しない。
- generics の listener を曖昧にするのは、raw type による近似で一致した listener を確定として示さないためである。edge は残すため、影響の伝播は途切れない。
- 出典: [EventListenerIndex.java の rawApproximation の判定](https://github.com/Fukuemon/depwalk/blob/8e5f43e8bb2fb2ea267bd5eeb27d691cfc255333/analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/spring/EventListenerIndex.java#L68-L70)
- 出典: [EventEdgeEmitter.java の resolution の決定](https://github.com/Fukuemon/depwalk/blob/8e5f43e8bb2fb2ea267bd5eeb27d691cfc255333/analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/graph/EventEdgeEmitter.java#L130-L138)

### 4. callable の invocation の edge は、method reference なら参照先のメソッドへ、lambda なら定義した側の囲むメソッド（標識つき）へ張る

- lambda の本体を独立した node にしない既存の決定を保ち、囲むメソッドへの edge を「invoker はそのメソッドの中で定義されたコードを実行する」の意味で使う。
- 静的に追う範囲は、「同じメソッドの中」と「workspace のメソッドへの引数での受け渡しの 1 段」に限る。

### 5. Console は、`entryPoint` の key に限って metadata を意味として解釈し、表示する

「Output は metadata を意味として解釈しない」の唯一の例外にし、他の key の Console での表現は引き続き見送る。

## Considered Options

### 暗黙の呼び出しの Protocol での表現（決定 1）

| 選択肢                                                              | 強み                                                                                  | 弱み                                                                                                                        |
| ------------------------------------------------------------------- | ------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| **採用:** opaque な metadata と `JAVA_` の diagnostic code で閉じる | Protocol と Core の parser が変わらないため、他の言語の Analyzer への契約の影響がない | —                                                                                                                           |
| Protocol の schema を拡張する（新しい field、record）               | 言語によらない一級の表現になる                                                        | 契約の変更、Core の parser の改修、他の言語の Analyzer への負担が生じる。複数の言語の要求がない現時点では、過剰な設計である |

### イベントの edge の確度（決定 3）

| 選択肢                                                           | 強み                                                                                  | 弱み                                                                                                             |
| ---------------------------------------------------------------- | ------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------- |
| **採用:** broadcast の意味論の専用の規則にする                   | 合致した listener への edge を、複数でも確定として示せる                              | —                                                                                                                |
| DI の候補の規則を流用する（複数の listener は `ambiguous`）      | 規則が単純                                                                            | すべて実行される listener の群が「曖昧」と表示され、利用者が確度を読み違える                                     |
| **採用:** generics で過剰に一致しうる listener を `ambiguous` に | 近似で一致した listener を確定として示さない。edge を残すため、影響の伝播が途切れない | 実行時に呼ばれる generics の listener も `ambiguous` と表示される                                                |
| 条件のない listener はすべて `unique` にする                     | 規則が単純                                                                            | 実行時に呼ばれない listener への edge が確定と表示され、利用者が確度を読み違える                                 |
| 型引数まで突合する                                               | Spring と同じ基準で listener を選べる                                                 | 型引数の代入可能性の判定を新たに実装する必要がある。引数の静的な型の型引数を導けない場合の扱いも決める必要がある |
| generics の listener を突合の対象から外す                        | 誤った edge を出さない                                                                | 実行時に呼ばれる listener への edge も消え、影響の伝播が途切れる                                                 |

### callable の invocation（決定 4）

| 選択肢                                                                                  | 強み                                          | 弱み                                                                                          |
| --------------------------------------------------------------------------------------- | --------------------------------------------- | --------------------------------------------------------------------------------------------- |
| **採用:** method reference は参照先へ、lambda は囲むメソッドへ標識つきで edge を張る    | callable を経由した暗黙の呼び出しを観測できる | lambda への invocation の edge は囲むメソッドの全体への近似で、粒度が粗い（標識で明示する）   |
| callable は diagnostic だけにする（edge を張らない）か、method reference だけに対応する | —                                             | 影響の伝播が途切れたままになり、callable を経由した呼び出しを edge として追う要求を満たさない |

## Consequences

### Positive

- entry point、イベント、callable の暗黙の呼び出しを観測でき、caller を探索したときの終端の根拠を示せる。
- Protocol と Core の parser が変わらないため、他の言語の Analyzer への契約の影響がない。
- generics の listener への edge を残すため、caller と callee の探索が途切れない。

### Negative

- lambda への invocation の edge は、囲むメソッドの全体への近似で、粒度が粗い。
  - 標識で明示する。
- Console が metadata を解釈しない契約に、例外が 1 つ入る。
  - 対象の key を `entryPoint` に固定して、例外が広がるのを防ぐ。
- 実行時に必ず呼ばれる generics の listener への edge も `ambiguous` と表示され、確度が実際より低く見える。
- `ambiguous` の理由が条件か generics かは、`conditional` の有無からしか読み取れない。
