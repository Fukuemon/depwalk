---
type: feature-design
title: "Java Analyzer: 解析エンジン"
description: 型の解決、bytecode member の補完、Spring DI、完全性の gate、暗黙の呼び出し
status: stable
governs:
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/sootup
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/javac
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/context
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/augment
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/spring
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/completeness
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/graph
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/pipeline
verified_commit: d44c349300a64279c33deec4daf393184b19e42c
---

# Java Analyzer: 解析エンジン

## Overview

解析エンジンは、**ソースから呼び出し関係をどう解決するか**を担う。  
呼び出し先は javac の呼び出し先索引を先に引き、javac の結果を使えないときに JavaParser の SymbolSolver で解決する。  
型の解決と AST の走査には JavaParser を使い、SootUp で型の階層、override、interface の実装の候補を索引にし、Spring の DI で候補を絞り込む。  
解決できなかった call の扱い（救済するか、未解決として完全性の gate に残すか）も、解析エンジンが持つ。

Java Analyzer の全体は [Java Analyzer の Design Doc](../../../../../../../../DesignDoc.md) にある。  
この文書で使う語（JavaParser、SymbolSolver、SootUp、bytecode member、救済、完全性の gate）も、同じ文書にある。

## Scope

対象は次のとおり。

- `user.save()` の `user` が何型かを決める方法（型の解決）
- ソースに現れない Lombok の生成メソッドを解く方法（bytecode member の合成と注入）
- interface を越える呼び出しで、実装クラスの候補を絞る方法（Spring DI）
- 解決できなかった呼び出しの扱い。
  - 救済するか、未解決として結果を失敗にするか。
- framework が実行時に起動する暗黙の呼び出しの解決

対象外は次のとおり。

- source root と classpath の決め方。
  - [discovery の文書](../discovery/DesignDoc.md) にある。
- 解決の結果を Protocol の record へ写す規則（methodId、帰属型、metadata、code）。
  - [Protocol への写像の文書](../protocol/DesignDoc.md) にある。

## Design

### 型の解決

JavaParser（AST の解析）と SymbolSolver（型の解決）を使い、次の `TypeSolver` をこの順に登録する。

- `ReflectionTypeSolver`（JDK の標準の型）
  - JDK の型は、Analyzer が動く JVM の型を使う。
- `JavaParserTypeSolver`（対象のプロジェクトの source root ごとに 1 つ）
  - bytecode member の索引があるときは、`MemberAugmentingTypeSolver` で包む。
- `JarTypeSolver`（classpath の jar ごとに 1 つ）
- `ClassLoaderTypeSolver`（classpath の classes directory）
  - classpath に classes directory が 1 つでもあるときだけ登録する。
  - classpath の全 entry を 1 つの `URLClassLoader` で共有し、module をまたぐ型の参照でも class の load が失敗しないようにする。

source root の solver を classpath の solver より先に登録し、ソースの宣言を bytecode より優先する。

明示の `sourceRoots` の方式では、`analysisRequest.metadata.classpath` の key を**必須**にする（空の配列でもよい）。  
自動 discovery の方式では、custom tooling model が project ごとの compile classpath と classes output を提供する。  
request の metadata に `classpath` があれば、共通の extra として全 context へ足す。  
自動 discovery のときに `javaLanguageLevel` と `javaPreview` を指定するのは不正にする。  
両 key とも、要素の数が 1 でない配列（0 件、2 件以上）と、string でない要素は、`JAVA_INVALID_REQUEST` として解析の開始の前に拒否する。

`classpath` の各要素には、依存の jar か compile 済みの classes directory を指定できる。  
自分のプロジェクトの bytecode を引くときは、解析の対象のプロジェクトの classes output directory も `classpath` の配列へ足す。  
Gradle なら `build/classes/java/main` である。  
classes output を渡すための専用の metadata の key は持たない。  
SootUp は、ソースから得た binary name と一致する `.class` を classpath の上で引き、自分のプロジェクトの class と依存の class を区別する。

pre-flight のチェック（classpath の key の有無、指定した jar か classes directory の存在と読み取りの可否）は、解析の開始の前に一括で行う。  
明示された classpath の entry の欠落と読み取り不能は `JAVA_MISSING_JAR` の fatal にし、`error` record と非ゼロの exit ですぐに止める。  
明示された入力の欠落を部分的な解析へ落とすと、出力済みの `methodSymbol` と `callEdge` が「一見成功した出力」として観測されうるためである。

`JAVA_SOOTUP_UNAVAILABLE` で続けられる fallback は、pre-flight を通った入力について、次の場合に限る。

- SootUp が class file を解釈できないか、索引にできない。
- 自動 discovery の model から来た classes output がまだ作られていない。
- 明示の方式で、自分の project の classes output そのものが classpath に指定されていない。
- model から来た compile classpath のうち、workspace の中の project の依存の build output が、build されておらず存在しない。

これらの場合は、対象と原因を diagnostic に出力し、JavaParser の結果だけでソースだけの解析を続ける。  
workspace の中の build されていない entry を除いても、依存の project の source root が solver へ入るため、型の解決は依存の context のソースが補う。  
model の取得は task を実行しないため、fresh checkout ではこの欠落がふつうの状態である。

次の entry の欠落と読み取り不能は `JAVA_MISSING_JAR` の fatal にし、fallback しない。

- 利用者が classpath の entry として明示した classes directory と jar
- model が解決済みの compile classpath として返した、workspace の外の external の artifact

ソースだけでは生成 member を救済できず、primary call diagnostic が残れば、終端で `JAVA_INCOMPLETE_ANALYSIS` になる。  
fatal は、先に出した warning の record を無効にする。  
そのため、SootUp を使えなかった context の数を、`JAVA_INCOMPLETE_ANALYSIS` の error metadata（`sootUpUnavailableContexts`）へ自己完結に持つ。  
bytecode の救済がなかったことが原因の未解決を、fatal の後も診断できるようにするためである。

SootUp の依存は、`sootup.core`、`sootup.java.core`、`sootup.java.bytecode.frontend` の 3 つに限る。  
この 3 つは、bytecode の `AnalysisInputLocation` と `View` に要る最小の module である。  
バージョンは `analyzers/java/build.gradle.kts` にある。  
`sootup.callgraph` は足さない。  
SootUp に任せる範囲は [Java Analyzer の Design Doc の「解析の 3 段」](../../../../../../../../DesignDoc.md#解析の-3-段) にある。  
ADR: [SootUp と Spring DI の解決を導入する](../../../../../../../../../../adr/adopt-sootup-and-spring-di-resolution.md)

### 見える範囲と依存をたどった範囲

見える範囲は、Gradle の build model が返す compile classpath の project の依存の一覧である。  
見える範囲は推移的な `api` の依存を含み、依存先の `implementation` と `compileOnly` の依存は含まない。  
`files(...)` で直接読む project の出力も、見える範囲に含まない。  
依存をたどった範囲は、見える範囲の一覧を context ごとに推移的にたどった範囲を指す。  
依存をたどった範囲にあって見える範囲に無い project を、見えない project と呼ぶ。  
`files(...)` で直接読む project が依存をたどった範囲にあるときは、見えない project になる。  
その project をビルドしていないと、その型への呼び出しは解決できない呼び出しの診断になり、ビルドすれば線が出る。  
依存の無い 1 つの project と、`sourceRoots` を指定する request には、見えない project が無い。

型の解決と呼び出し先には、見える範囲を使う。  
見えない project の型が見える型より優先されると、診断なしで誤った線が出るため。  
例は、`import *` で読む型と同じ単純名の型が、同じ package の名前で見えない project にある形。  
JavaParser の型の解決につなぐ依存の source root も、見える範囲にする。

javac の呼び出し先索引の扱いは次のとおり。

- 見えない project がある context では、javac の呼び出し先索引を見える範囲と依存をたどった範囲の 2 つ作る。
  - 依存の signature（戻り値や引数の型）に見えない型があると、見える範囲の索引だけでは呼び出しを解決できず、線が欠けるため。
- 見えない project が無い context では、javac の呼び出し先索引を 1 つだけ作る。
- どちらの context でも、型階層の索引は作り直さない。
- 呼び出し先は見える範囲の結果を優先し、見える範囲で解決できない呼び出しにだけ、依存をたどった範囲の結果を使う。
- 依存をたどった範囲の結果が、見えない project の型を指すときは捨てる。
  - ソースの無い型は、`.class` が見えない project の classes output だけにあるときに当たる。
- 依存をたどった範囲の索引だけが解決した呼び出しは、依存をたどった範囲の JavaParser で解決し直した結果を捨てる条件に当たるとき、javac の結果を使わず JavaParser の解決に回す。
  - 対象は、受け手の型の違い、候補の絞り込みが変わる引数の違い、見えない project の型かその値を読む呼び出し、および method reference の扱いとする。
- 見えない project の型かどうかは、宣言のファイルがどの source root にあるかで判定する。
  - source root が入れ子のときは深い側で決める。
  - 同じ directory を両方の project が指すときは見えると判定する。
- 依存をたどった範囲の索引を使えない context は、javac の索引を使えない扱いにし、JavaParser の型の解決も依存をたどった範囲のままにする。
  - 結果は範囲を狭めないときと同じになる。
- 見える範囲の索引だけが使えない context は、依存をたどった範囲の結果から、見えない project の型を指すものを捨てて使う。
  - このとき、context ごとに `JAVA_JAVAC_UNAVAILABLE` の warning を 1 件出し、解析は失敗にしない。
  - warning の message は、compile classpath に狭めた索引だけが使えないこと、理由、context id を含む。
  - この context は、stderr の要約行の `javacUnavailableContexts` に数えない。

2 回の javac がどちらも解決できない呼び出しのうち、見える範囲の JavaParser でも解決できない呼び出しは、依存をたどった範囲の JavaParser で解決し直す。  
見えない型を signature に持つ overload があると、見える範囲の JavaParser では解決できないことがあるため。  
解決し直すのは、見えない project があり、javac の索引を使える context だけとする。  
依存をたどった範囲の JavaParser は、解決し直しが要るときに初めて作る。

解決し直した結果を使うかの判定では、呼び出しの名前と引数の数に合う宣言を候補と呼ぶ。  
lambda を受けられない宣言は候補から除き、`this(...)` と `super(...)` は候補が 1 つでも 2 つ以上と同じに扱う。  
依存をたどった範囲の JavaParser で解決し直した結果は、次のどれかに当たるときに使わず、解決できない呼び出しの診断にする。

- 解決し直した結果が、見えない project の型を指す。
- 受け手の型が 2 つの範囲で違う。
  - 型引数と親の違いも含む。
  - ただし候補が 1 つのときは、選んだ method の宣言元が見える範囲の受け手の型か親にあれば使う。
- 候補が 2 つ以上あり、型が 2 つの範囲で違う引数について、2 つの型を渡せるかどうかが全ての候補で同じだと確認できない。
  - 境界が無く、同じ宣言のほかの parameter に出てこない、その method か constructor 自身の型変数だけの parameter は、どの参照型も渡せると判定する。型引数を書いた呼び出しは除く。
- 候補が 2 つ以上あり、受け手か引数の式が見えない project の型かその値を読み、受け手と引数の型が 2 つの範囲で一致すると確認できない。
  - 見えない project の型かその値を読む式には、その型の method と field、自分の context の変数と method を通して読む値、配列、型名、`new`、cast、lambda の本体を含む。
  - 型が違っても、全ての候補で 2 つの型を渡せるかどうかが同じだと確認できる引数は、一致と同じに扱う。

method reference の扱いは次のとおり。

- `java.lang.Object` の method への参照は、scope の外のため線も診断も出さない。
- 名前の合う method の組が 2 つの範囲で違うときは捨てる。
- 組が同じで overload があり、参照を渡す呼び出しの受け手か引数の型が 2 つの範囲で違うときは、参照の対象の型が変わり得る場合に捨てる。

解決できない呼び出しの診断が出ると、`allowIncompleteAnalysis` を指定しない実行は失敗する。

解決し直しと型の親の調査に使う依存をたどった範囲の JavaParser は、依存の project の classes output も読む。  
依存をたどった範囲の javac が `.class` を読むので、そろえないと受け手と引数の名前が javac と違う型に結び付くため。

bytecode の member の索引と、型階層の索引は、依存をたどった範囲を使う。

実行時の候補は、interface の実装、Spring の event listener、型の階層、Spring の Bean の型を指す。  
実行時には、compile classpath に無い project の実装も呼ばれ得る。  
そのため、実行時の候補を決める型の親をたどる規則は次のとおり。

- 自分の context のソースで宣言した型の親は、見える範囲の結果を使う。
  - 見える範囲でたどれないときは、依存をたどった範囲でたどり、見える範囲で同じ単純名が別の型になる親はたどらない。
- 依存の project の型の親は、例外の有無に関わらず、依存をたどった範囲でたどる。
  - 見える範囲の parser は、見えない project の型の代わりに、同じ単純名の別の型に例外を出さずに結び付けることがあるため。

`publishEvent` の受け手と引数の式の型を見える範囲で求められないときは、依存をたどった範囲の同じ式で求める。  
2 つの範囲で型が食い違う式は使わない。  
引数の型が決まらないときは、`JAVA_EVENT_UNRESOLVED` の診断を出す。

制約は次のとおり。

- javac が通らない入力では、呼び出し先が決まりそうな呼び出しでも、解決できない呼び出しの診断になり、`allowIncompleteAnalysis` を指定しない実行が失敗することがある。
- lambda の引数の型に、見えない project の型と同じ単純名の型を書く呼び出しは、javac が通る入力でも、解決できない呼び出しの診断になることがある。
- 見えない型と同じ単純名の型が受け手か引数の型の親にあり、引数に見えない型を含む overload の戻り値の型が違うと、javac が通る `k(h.g(this, null))` と `T v = h.g(this, null)` が失敗する。
  - `allowIncompleteAnalysis` を指定しない実行で失敗する。
- 引数の型を間違えて別の overload を指し得る呼び出しと method reference は、線を出さず診断にする。
  - そのため、`allowIncompleteAnalysis` を指定しない実行が失敗する。
- 呼び出しを捨てても、依存の project がビルド済みのときは診断が出ない形がある。
  - 例は `h.pick(null).o(this)`。
- `java.lang.Object` の method を override した method への method reference は、override への線を出さない。
  - 例は `p::toString`。
- 見える範囲の javac の索引だけが使えない context では、誤った線が残ることがある。
- 依存の project の型の親が、その project から見えない同じ名前の型と間違えられ、診断なしで listener へ線が出ることがある。

#### 正しい線が失われる書き方

次の条件がすべて重なると、正しい線が消えて解決できない呼び出しの診断になり、`allowIncompleteAnalysis` を指定しない実行が失敗する。

- 渡す値か呼び出す相手の型、またはその親と同じ単純名の、見えない型がある。
- 呼び出し先の引数に見えない型が含まれ、見える範囲だけでは呼び出しを解決できない。
- 次のどれかの書き方で、どの宣言が選ばれるかを確認できない。
  - 受け手の型が 2 つの範囲で違い、名前と引数の数が合う宣言が 2 つ以上ある。
    - 型引数と親の違いも含む。例は `H<Own0> h` の `h.f("s", null)`。
  - 宣言が 2 つ以上あり、型が 2 つの範囲で違う引数があり、次のどれかに当たる。`this(...)` と `super(...)` は宣言が 1 つでも当たる。
    - 候補に可変長引数がある。
    - その位置の parameter か渡す引数が、primitive か配列である。
    - parameter が型変数で、ほかの parameter にも出る、境界がある、型の型変数である、または呼び出しに型引数を書いた。
    - parameter が境界の無い wildcard 以外の型引数を持つ型で、引数をその型に渡せる。例は `Iterable<Object>`。
    - 引数が lambda で、本体の戻り値の型が違う。例は `Supplier<Object>` と `Callable<CharSequence>` の overload に渡す `() -> p`。
    - 引数の型かその親の一部を解決できない。
    - 候補のどれかに対して、2 つの型を渡せるかどうかが違う。
  - overload のある method reference を渡し、受ける呼び出しの受け手か引数の型が違う。
    - 例は `a.hk(this::o, p, null)`。

正しい線が失われて失敗する動きは、依存の project がビルド済みでも起きる。  
ただし、次の形は依存の project をビルドしていないときだけ起きる。  
`LL` は見えない型を含む引数を指す。

- `f(Object, LL)` と `f(Object, LL, Object...)` の overload への `f(p, null)`
- 可変長引数を持つ constructor 1 つだけへの `super(null, p)`

同じ条件のよく似た書き方では、範囲を狭めない解析が違う method への線を診断なしで出す。  
どの宣言が選ばれるかを確認できないときは、解決できない呼び出しの診断で知らせる。

### javac 呼び出し先索引による解決

呼び出し先は、`analysis/javac` の呼び出し先索引を先に引く。  
対象は method call、`new`、`this(...)` と `super(...)`、method reference、constructor reference とする。  
JavaParser と javac の結果が違うときは、javac の結果を使う。  
javac が使えないとき、呼び出しの位置が合わないとき、javac が不採用にしたときは、原則として JavaParser の解決と、失敗したときのバイトコード救済および除外の分類に進む。  
ただし、生成されるメンバーを知れないために呼び出し先が分からない呼び出しは、後段の JavaParser の解決とバイトコード救済の両方に渡さず、`JAVA_UNRESOLVED_SYMBOL` の診断に残す。  
その呼び出しが `publishEvent` のときは、イベントを受け取るメソッドへの線は別に出る。  
javac の結果を使う処理の中で出た例外は捕まえず、解析の失敗にする。  
ADR: [Java の呼び出し先の特定に javac の Compiler Tree API を追加し、JavaParser と併用する](../../../../../../../../../../adr/adopt-javac-compiler-tree-api.md)

- **起動と非実行の境界**: context ごとに `ToolProvider.getSystemJavaCompiler()` を `-proc:none` と空の `-processorpath` で起動する。
  - `getClassLoader` で対象 classpath のクラスローダーを返さないことで、annotation processor と javac plugin のどちらも実行しない。
  - 生成 member スタブ化のための parse でも同じ起動オプションと file manager を使う。
  - 言語レベルは context の設定から `--release`（および対応時は `--enable-preview`）へ写像する。
- **module-info.java の扱い**: `module-info.java` は javac に渡さず、context を unnamed module として解析する。
  - 渡すファイルから外し、`-sourcepath`（依存する context の source root を含む）から javac が参照しても返さない。
  - javac に渡すファイルが 1 つも残らない context では、javac を起動せず、利用できる空の索引にする。`JAVA_JAVAC_UNAVAILABLE` は出さない。
  - 理由は次のとおり。
    - `module-info.java` を渡すと named module になり、classpath の型を読めないため。
    - 依存の source root の `module-info.java` を javac が見つけると、解析対象のファイルもその module に属する扱いになり、コンパイルエラーになるため。
    - 解析の目的は呼び出し先の特定で、module の境界は検証しないため。
  - 制約は次のとおり。
    - `requires` が足りず javac ではコンパイルできないコードでも、線が出る。
    - language level が 8 の context に `module-info.java` があると、JavaParser がこのファイルを読めず、解析の全体が `JAVA_PARSE_ERROR` で失敗する。
    - module の宣言で型の見え方が変わるコードでは、javac が module を使うときと違う型を選び、`JAVA_UNRESOLVED_SYMBOL` などの診断なしで誤った線が出ることがある。
      - `requires` していない JDK の module と同じ package とクラスを、解析するプロジェクトが持つ形。JDK の側の型として解析し、引数の型だけが違う別のメソッドに線が出ることがある。
        - 例は、`module a { }` のプロジェクトが `org.w3c.dom.Node` を持ち、`requires` していない `java.xml` にも同じ型がある形。
      - 2 つの module が同じ完全修飾名の型を持ち、片方だけが package を公開している形。classpath で先にある型として解析し、別のメソッドに線が出ることがある。
- **型の名前と違うファイルにある型**: 型の名前から決まる path（source root、package のディレクトリ、`<型の名前>.java`）に無いトップレベル型は、型の名前を持つ別名のファイルとして javac の一覧に足す。
  - javac は `-sourcepath` の型をファイルの名前で package に登録するため、型の名前から決まる path に無いトップレベル型は、そのファイルを読むまで package に無い扱いになる。同じ単純名の型が `import *` や `java.lang` にあると、javac はそちらを選び、診断なしで誤った線が出る。
  - 別名のファイルの内容は元のファイルと同じにする。
  - 型の名前は、source root の Java ファイルを context ごとに javac で parse して調べる。コンパイルの対象のファイルは除く。
    - 調べるのは、解析する context 自身と、その compile classpath で見える依存の context の source root とする。
    - classes output のディレクトリがある context は調べない。ビルド済みの context で `.class` が無い型は、build がコンパイルしないファイルのことがあるため。
    - compile classpath に無い project（依存の先の `implementation` の project など）は調べない。その型は Java の規則で見えないため。
  - 当たる例は次のとおり。
    - `package-info.java` に書いた型
    - 別の名前のファイルに書いた型（2 番目以降の型を含む）
    - package の宣言とディレクトリが合わないファイルの型
  - 別名を足さない型は次のとおり。
    - コンパイルの対象のファイルの型。javac がすでに読んでいるため。
    - 型の名前から決まる path のファイルが、どれかの source root にある型。javac がそのファイルを見つけるため。
    - `.class` が classes output にある型。javac が `.class` を読むため。
      - ソースから読むと、スタブを差し込まない型の `.class` にだけあるメソッドの呼び出しが javac の索引で不採用になり、ビルド済みの build で線が減る。
    - compile classpath の jar かディレクトリに同じ完全修飾名の `.class` がある型。javac がその `.class` を読むため。
      - 別名を足すと、ソースのファイルが `.class` より優先され、ソースに無いメソッドの線が減る。
    - 読めないファイル（読み取りの権限が無いなど）の型。1 つのファイルで context の javac の索引を使えなくしないため。
  - 型を調べる処理が `IOException` か実行時の例外で失敗した context は、別名なしで javac の索引を作る。例は、javac の parser が深い式で失敗する形。
    - 型を調べる処理の失敗で、context の javac の索引を使えなくしないため。
    - 別名なしで索引を作った場合は、同じ単純名の型が `import *` や `java.lang` にあると、そちらの型へ診断なしで線が出ることがある。
  - 制約は次のとおり。
    - 型を調べる context（classes output が無く、解析する context から見えるもの）では、`exclude` で外したファイルの型も、あるものとして別名を足す。呼び出し先が解析の対象の外になるので、型の名前のファイルにある型を `exclude` した場合と同じく、線は出ない。
      - そのファイルが build に入っていない場合は、正しい線が消えるか、解析が `JAVA_INCOMPLETE_ANALYSIS` で失敗することがある。
    - 読めないファイル（読み取りの権限が無いなど）にある型は別名を足さないため、同じ単純名の型が `import *` で見えると、そちらの型へ診断なしで線が出ることがある。
    - javac の索引を使えない context では、この扱いは使われない。JavaParser の解決に進み、依存の型の signature を通る呼び出しと、package の宣言とディレクトリが合わない型で、診断なしで誤った線が出ることがある。
    - classes output のディレクトリがある context（中が空の場合を含む）で、型の `.class` だけが無い形（一部だけビルドした形）では、別名を足さない。同じ単純名の型が `import *` や `java.lang` にあると、そちらの型へ診断なしで線が出ることがある。
    - `sourceRoots` を指定する request では、`metadata.classpath` にディレクトリが 1 つでもあると、classes output がある扱いになり、別名を足さない。`include` などで解析の対象から外したファイルの型で、同じ誤った線が出ることがある。
    - 未ビルドの project で、Gradle の設定（`sourceSets` の `exclude` など）でコンパイルから外したファイルの型は、build に入っていないことを区別できない。別名を足すため、その型へ誤った線が出ることがある。
- **source binary name の重複の確認**: 異なる解析 context が同じ binary name を宣言すると、`methodId` で区別できないため、`JAVA_INVALID_SOURCE_ROOTS` で失敗する。
  - 確認は 2 段階で行う。
    - 1 段目は parse の前で、source root からの相対 path が同じ Java ファイルを調べる。
    - 2 段目は parse の後で、型の binary name を調べる。
  - `module-info.java` と `package-info.java` は 1 段目から除く。path が型の名前を表さず、同じ path が複数の context にあってよいため。
    - `module-info.java` は型を宣言しない。
    - `package-info.java` は公開しない型を書けるため、その型の名前の重複は 2 段目で失敗する。
- **生成 member のメモリ内スタブ補完**: ソースに無い生成 member は、自 context とその索引が使う範囲（見える範囲か依存をたどった範囲）の依存 context の `classesOutputs` の `.class` から読む。
  - 宣言スタブをメモリ上の `JavaFileObject` に差し込んで javac に渡す。依存のソースは、javac がパッケージを一覧したときに、そのファイルをまとめてスタブ化する。
  - interface、annotation 型、ローカルクラスとその member の型には、スタブを差し込まない。
  - スタブを差し込まない型の `.class` にだけあるメソッドは、同じ名前の宣言がソースに無くても記録し、記録に当たる呼び出しを javac 索引で不採用にする。constructor は、ローカルの型（ローカルクラス、ローカルの record と enum、それらの member の型）のうち明示の constructor を持つ型を記録の対象にする。
    - `.class` の constructor の数がソースの側の constructor の数より多い場合に記録し、その型の constructor の呼び出しを引数の数によらず javac の索引で不採用にする。
    - `.class` の側は synthetic の constructor を数えない。ソースの側は javac がソースから作る constructor（record の canonical constructor など）も数える。
    - 引数の数ではなく constructor の数を比べるのは、ローカルクラスの constructor が捕捉した値の引数を `.class` に持ち、引数の数がソースとずれるため。
    - 明示の constructor を持たない型には、この記録をしない。
  - ローカルクラスとその member の型（スタブを差し込まない型）の `.class` にだけあり、ソースに宣言が無い field を記録する。synthetic の field は除き、interface は対象にしない。
    - 記録には、名前に加えて型と private かどうかを持つ。
    - `.class` が無いローカルクラスには、この記録が無い。
  - 同じ名前のメソッドがソースに無いときは、引数数が同じ生成メソッドが複数あってもすべてスタブ注入して javac に選ばせる。
  - ソースに同じ名前で引数数が競合する宣言があっても、`.class` にだけある別の型の constructor とメソッドはスタブにして javac に選ばせる。
    - 引数の型がソースの宣言と同じものはスタブにしない。名前に `$` を含む型は入れ子の型と区別できないため、`$` で区切る名前と区切らない名前の両方で比べる。
    - enum の constructor と、引数の数が record の component の数と同じ record の constructor は、スタブにしない。これらの呼び出しは診断に残る。
  - javac がスタブを選んだ呼び出しと method reference で、宣言する型のソースに引数数が競合する overload があるときは、ソースの overload が引数を受け取れないと言い切れる場合だけ採用する。言い切れない場合は不採用にする。
    - 受け取れる overload がソースにあると、`.class` が古いのか生成されたメンバーなのかを区別できない。どれも受け取れなければ、`.class` の宣言が無いとソースをコンパイルできない。
      - `.class` の宣言が無いとコンパイルできないと言えるのは、判定に使う型がスタブの有無で変わらないときに限る。
    - 型の代入可否は javac の `Types` で判定する。
    - 受け取れるとみなす例は次のとおり。
      - 解決できない型と継承元が欠けた型の引数
      - switch 式
      - 型引数を持つメソッドの呼び出しの結果
      - interface か型変数の仮引数に渡す lambda と method reference
    - 調べるソースの overload は次のとおり。
      - constructor は宣言する型だけにする。
      - メソッドは宣言する型、受け手の型、それらの supertype を調べる。修飾しない呼び出しは、囲むクラスとその supertype、名前が合う static import（`*` を含む）の型とその supertype も調べる。
    - 宣言する型のソースに引数数が競合する overload が無いスタブは、引数の型を見ずに採用する。
  - 同じ名前のスタブがソースの overload と引数の数で競合する method reference は、渡し先の型が参照から推論されずに決まらないときに不採用にする。javac がスタブを選んでも、ソースの宣言を選んでも当たる。
    - メソッドでは宣言する型、受け手の型、それらの supertype のどれかで競合するものを対象にする。constructor では宣言する型で競合するものを対象にする。
    - ソースの overload が 1 つだけの method reference は、javac が仮引数と戻り値の型を型の推論に使う。スタブが足されると使わなくなり、周りの型が変わる。
    - 渡し先の型が決まると扱うのは次の場合に限る。括弧と条件式の側は、外側の式をたどる。
      - 型を明示した変数の初期化、代入、cast、配列の初期化子、メソッドの `return`（lambda の中の `return` は除く）
      - メソッドと constructor の引数で、次の両方を満たす場合。匿名クラスの constructor は除く。
        - 同じ名前で引数の数が合う候補（スタブを含む）が 1 つだけである。
          - override されたメソッドは、override する側と合わせて 1 つに数える。override の関係にないメソッドは、仮引数の型の erasure が同じでも別の候補に数える。
        - 関数型の仮引数が受け取る引数の型に、推論する型変数（型引数を明示しないメソッドの型変数、diamond のクラスの型変数）が現れない。
    - 残る形の例は次のとおり。
      - 型を明示した変数への `Svc::new` の代入
      - `Stream<String>` の `map(Svc::key)`
      - 型引数を明示した呼び出し
    - 不採用になる形の例は次のとおり。
      - `Comparator.comparing(Svc::key)`
      - `collect(Collectors.groupingBy(Svc::key))`
      - lambda が返す method reference
      - overload があるメソッドの引数
      - switch 式の側
  - スタブにできないメンバーは、`analyze()` 後の erasure 型の比較で対象型・名前・引数数を記録し、記録に当たる呼び出しを javac の索引で不採用にする。
    - 対象は次のとおり。
      - 型構文を書けないメンバー
      - 単純名が同じ別の型の overload
      - interface や annotation 型など、スタブを差し込まない型のメンバー
    - 宣言の位置は、型ごとに 1 回の走査で得る。
  - `TYPE_USE` アノテーションが付いた引数型は基底型を取り出して比較する。
  - 引数あり生成 constructor と併用する引数なし生成 constructor もスタブ注入する。
  - 生成された入れ子の型は、種別（class・interface・enum・record）と superclass・interfaces をスタブへ書く。正しく書けない型はスタブ化しない。名前が `$` で始まるか終わる型も、書けない型にする。
  - 出力は `project-bytecode` の契約（`sourceLocation: null`、`ownerSourceLocation`、`calleeOrigin: "project-bytecode-member"`）を保つ。
  - 挿入区間を記録することで、元ソースの行・列をずらさず、実ソース宣言と注入スタブ宣言を区別する。
  - 外部 jar にある同名クラスからはスタブ注入せず、型名経由の生成 instance メソッド呼び出しも偽の edge にしない。
- **文の単位の不採用**: 欠落か ERROR がある文は、文の全体で javac の結果を使わない。型の推論が伝わる先（引数の lambda、匿名クラスの本体、パターンの変数）を、形ごとに追わない。
  - 文の単位は、メソッドと初期化子の block の直下の文と、型の直下の field と enum の定数である。
  - 文の中の次のどれかで、文を不採用にする。
    - 選択に関係する ERROR 診断が文の範囲に重なる。
    - 式か変数の型が、エラー型か欠落階層である。
    - 呼び出し、生成、method reference を採用できない。
    - 信用しない変数か、書けない field を使う。
    - 使用位置を囲むクラスの継承元が欠けるときに、そのクラスの中で無修飾の field か型を使う。
      - ただし、継承元が欠けたクラス自身が宣言した field と static の入れ子の型は不採用にしない。
        - 自身が宣言した field は欠けた継承元の同じ名前の field を隠し、自身が宣言した入れ子の型は欠けた継承元の同じ名前の型を隠すため。型と field の組み合わせでは成り立たず、自身の入れ子の型は欠けた継承元の同じ名前の field を隠さない。
        - static の入れ子の型には、enum、record、interface のように暗黙に static になる型を含む。
        - static でない入れ子の型には、不採用にしない例外を適用せず、不採用のままにする。
      - 使用位置と、field か入れ子の型を宣言したクラスの間に、継承元が欠けた内側のクラスがあるときは不採用にする。
      - 継承元が欠けたクラス自身が宣言したメソッドには、不採用にしない例外を適用しない。欠けた継承元に、より適した overload があり得るため。
  - 不採用の文で型を推論した変数は、信用しない変数にする。
  - checked 例外の未処理は不採用の根拠から外す。抽象メソッドの未実装は該当クラスと下位型上の未実装抽象メソッド名と同じ呼び出し・method reference を不採用にする。
- **呼び出し先の不採用**: 次の呼び出しと field を使う式は採用せず、文の単位の規則に従う。
  - javac がスタブを選んだ呼び出しと method reference で、宣言する型のソースに引数数が競合する overload があり、ソースの overload が引数を受け取れないと言い切れないもの。
  - スタブにできないメンバーの記録に当たる呼び出し。受け手が型変数か交差型のときは全ての上限の型を調べる。囲んでいるクラスのメンバーでない無修飾の static メソッドは、名前が合う static import（`*` を含む）の型も調べる。static import した field を使う式は、import した型の書けない field も調べる。
  - ローカルクラスとその member の型の `.class` にだけある field の記録に隠される field（継承した field、外側のクラスの field）を使う式。その field を使う文は、文の全体で javac の結果を使わない。
    - 生成 field の型と隠される field の型が同じと言い切れるときは、不採用にせず javac の結果を使う。型が同じなら、隠される field を使ったとしても呼び出し先は同じになるため。
      - 同じと言い切れるのは、primitive、generic でないクラスと interface の型、それらの配列で、型が一致するときに限る。
      - どちらかの型が generic のとき（生成 field に `Signature` 属性がある、型引数を持つ、型変数である、raw 型である）は、型が同じに見えても不採用にする。
    - 親クラスの private の生成 field は継承されないため、子クラスの型から親をたどるときは次の規則で扱う。
      - 使う型から親をたどって親クラスの private の生成 field に当たった道は、そこで打ち切り、その親より上は調べない。
      - 打ち切った後に別の道（interface）で使う field を宣言した型に着けば、隠さないとみなし、不採用にせず後段を止めない。
        - 例は、interface `J` が `log` を宣言し、`class L implements J` に private の `log` が生成され、`class M extends L implements J` が `log` を使う形。この形では `J.log` への線が出る。
      - 別の道で宣言元に着かず、使う型が宣言元の子である場合は、不採用にして後段を止める。private の field が宣言元の field の継承を遮るため。
        - 例は、`B` が `log` を宣言し、`class L extends B` に private の `log` が生成され、`class M extends L` が `log` を使う形。
      - 使う型が宣言元の子でなく、生成 field も見つからなければ、囲むクラスを引き続き調べる。
      - その field を持つクラス自身と、そのクラスを囲むクラスとしてたどるときは数える。例は、そのクラスの内側の匿名クラスからの使用。
  - `.class` が無いソースの型を通る呼び出しと field の参照。`.class` が無い型は、annotation で生成されるはずのメンバーが分からないため、選んだメンバーより適したものがあるかを判定できない。
    - 対象はソースのある型だけにし、外部 jar と JDK の型は対象外にする。
    - 継承したメソッドか field を選んだとき、受け手の型と、その supertype（class と interface）のうち宣言元の supertype でない型のどれかに `.class` が無い場合は採用しない。受け手が型変数か交差型のときは全ての上限の型を対象にし、生成した入れ子の型が途中にあってもその先の型を調べる。
      - 無修飾の static メソッドの呼び出しと無修飾の field を static import で選んだときは、名前が合う static import（`*` を含む）の型のうち宣言元の下位型にも、この規則を使う。
    - 無修飾の呼び出しで、選んだクラスより内側の囲んでいるクラスか、その supertype に `.class` が無い場合は採用しない。static import で選んだときは、全ての囲んでいるクラスを調べる。
    - 外側のクラスの無修飾の field を使う式で、使用位置との間の内側のクラスかその supertype に `.class` が無い場合は採用しない。外側のクラスと field を宣言した型の両方に `.class` があるときだけこの規則を使い、コンパイルしていないプロジェクトで線が減らないようにする。
      - `import static` した field はこの規則の対象外とする。
      - この field の規則では、内側のクラスの supertype にプロジェクトの出力の `.class` が無くても、依存の jar に `.class` があれば「`.class` がある」と数え、隠され得ると判定しない。数えるのは jar のファイルだけで、jar の `.class` の中の field は調べない。
      - 内側のクラス自身の `.class` は、プロジェクトの出力で判定する。継承したメンバー、無修飾の呼び出し、constructor の規則もプロジェクトの出力で判定する。
    - 宣言元より上の superclass と interface のどれかに `.class` が無いメソッドの呼び出しと method reference は採用せず、文の全体で javac の結果を使わない。
      - 宣言元の型自身に `.class` が無いとき、仮引数の無いメソッド、field の参照は対象にしない。匿名クラスは外側の名前のある型で判定し、可変長引数のメソッドは引数を渡さない呼び出しを含めて対象にする。
      - 書かれた型名の型とその superclass のすべてに `.class` があるときは、型名で呼ぶ static の呼び出しと型名の static の method reference を対象にしない。
      - `import static` の呼び出しも、対象にする import の型とその superclass のすべて、および囲むクラスとその supertype のすべてに `.class` があるときは対象にしない。
        - 対象にする import の型は、同じ名前を指定した `import static` の型のうち宣言元かその子の型があるときはそれらのすべてで、`*` の import の型は調べない。Java では、名前を指定した import が、`*` で取り込む同じ名前のメソッドを隠すため。
        - 名前を指定した import に当てはまる型が無いときは、`*` の import の型のうち宣言元かその子の型のすべてにする。どちらにも当てはまる型が無いときは、呼び出しを対象にする。
      - 上の型や、書かれた型名の型とその superclass の `.class` が依存の jar にあるときは、`.class` があると数える。
    - 明示の constructor を持つクラスに `.class` が無い constructor の呼び出しは採用しない。`this(...)`、`super(...)`、匿名クラスの親の constructor、constructor の method reference を含む。
    - 匿名クラスと enum の定数の本体は、自分の `.class` の有無を確認しない。親の型を確認する。
    - field を使う式が当たったときは、呼び出しと同じく、文の全体を不採用にする。
- **後段を止める呼び出し**: 生成されるメンバーを知れないために呼び出し先が分からない呼び出しは、後段へ渡さず `JAVA_UNRESOLVED_SYMBOL` の診断に残す。JavaParser の解決とバイトコード救済のどちらにも渡さない。
  - 後段の解決は生成されるメンバーを知らず、javac の索引が不採用にしても同じ誤った線を出し直すため。
  - 診断の metadata の `resolutionPhase` は `generated-member-guard` にする。止める単位は呼び出しで、同じ文のほかの呼び出しは後段に進む。
  - 呼び出し先の解決とバイトコード救済を止めても、呼び出しが `publishEvent` のときは、イベントを受け取るメソッドへの線は出る。
  - 対象は次に限る。
    - 内側のクラスかその supertype に `.class` が無いために、外側のクラスの無修飾の field が生成される field に隠され得る呼び出しと method reference
      - その field を受け手にする呼び出しと method reference、およびその結果を受け手にする連鎖の呼び出し
      - その field で型が決まった `var` の変数と、拡張 for の `var` の変数を受け手にする呼び出しと method reference。例は `var x = log; x.go("x")` と `for (var l : logs) l.go("x")` で、try-with-resources の `var` も含む。二段以上も含む（`var x = log; var y = x; y.go("x")`、`var z = x.child; z.go("x")`、`var xs = logs; for (var l : xs) l.go("x")`）。
      - その field を外側のインスタンスにする内側のクラスの生成（`log.new Q()`）と、その結果を使う呼び出し
      - その field が値になる switch 式（`->` の値と `yield` の値）と、代入の左辺がその field の式（`(log = null).go("x")`）を受け手にする呼び出しと method reference
    - ローカルクラスとその member の型の `.class` にだけある生成 field に隠される field を使う呼び出しと method reference。対象にする隠される field は、継承した field と外側のクラスの field。
      - 対象にする書き方は、`log`、`this.log`、`L.this.log`、`new L().log` のような受け手の型を通す参照、そのローカルクラスを継承する型や、内側の匿名クラスからの使用。
      - 受け手のたどり方（配列の要素、条件式、switch 式、代入、`var` の変数、内側のクラスの生成）は、外側のクラスの無修飾の field を対象にする場合と同じにする。
      - 対象にしない形は、`super.log` と `((B) this).log` のように親の型を指定する形と、使う型がソースで同じ名前の field を宣言している形。どちらも線が出る。
      - 生成 field の型と隠される field の型が同じと言い切れるとき（primitive、generic でないクラスと interface の型、それらの配列で一致するとき）は、後段を止めず javac の結果を使う。どちらかの型が generic のときは、型が同じに見えても後段を止める。
      - 親クラスの private の生成 field は継承されないため、使う型から親をたどって親クラスの private の生成 field に当たった道は打ち切り、その親より上は調べない。
        - 別の道（interface）で使う field を宣言した型に着けば、隠さないとみなし、後段を止めない。
        - 別の道で宣言元に着かず、使う型が宣言元の子である場合は、private の field が宣言元の field の継承を遮るため後段を止める。
        - 使う型が宣言元の子でなく、生成 field も見つからなければ、囲むクラスを引き続き調べる。
        - その field を持つクラス自身と、そのクラスを囲むクラスとしてたどるときは数える。
      - `.class` が無いローカルクラスには、この記録が無い。
        - そのクラスで使う継承した field は、後段を止めない。
        - 外側のクラスの field は、「内側のクラスかその supertype に `.class` が無いために、外側のクラスの無修飾の field が生成される field に隠され得る」という規則で止まる。
    - 宣言元より上の superclass と interface のどれかに `.class` が無いために、選んだメソッドより適した overload が生成され得るメソッドの呼び出しと method reference。および、その呼び出しの戻り値を受け手にする呼び出しと method reference
      - この規則で止める呼び出しの戻り値を受け手にする呼び出しと method reference も、後段を止めて診断に残す。
        - 例は `a.make("x").go("y")`、`var r = a.make("x"); r.go("y")`、`a.make("x")::go`。
        - 受け手のたどり方は、生成される field に隠され得る field の場合と同じにする。field の参照や `var` の変数などをたどり、引数はたどらない。
        - 対象外にした呼び出しの戻り値を受け手にする呼び出しと method reference は、後段を止めない。
      - 上の型の `.class` が依存の jar にあるときは、`.class` があるとみなす。
      - 宣言元の型自身に `.class` が無いときは対象にしない。匿名クラスは、外側の名前のある型で判定する。コンパイルしていないプロジェクトで、引数のある呼び出しがすべて解決できなくなるため。
      - 仮引数の無いメソッドは対象にしない。上の型に同じ形が生成されても override するため、選ぶ先は変わらない。可変長引数のメソッドは仮引数があるので、引数を渡さない呼び出しを含めて対象にする。
      - field の参照は対象にしない。宣言元の field が上の型の field を隠すため。
      - 書かれた型名の型（`import static` では対象にする import の型）とその superclass のすべてに `.class` があるときは、次の static の呼び出しと method reference を対象にしない。依存の jar にあるときはあると数え、interface の static メソッドは継承されないため、上の interface の `.class` だけが欠けるときは線が出る。
        - 型名で呼ぶ static の呼び出し（`D.of("x")` の `D`、`E.valueOf("ONE")` の `E`）と型名の static の method reference（`D::of` の `D`）
        - `import static` した呼び出し。同じ名前を指定した `import static` の型のうち宣言元かその子の型があるときはそれらのすべてを調べ、`*` の import の型は調べない。
          - Java では、名前を指定した import が、`*` で取り込む同じ名前のメソッドを隠すため。
          - 名前を指定した import に当てはまる型が無いときは、`*` の import の型のうち宣言元かその子の型のすべてを調べる。どちらにも当てはまる型が無いときは、呼び出しを対象にする。
          - 囲むクラス（匿名クラスとローカルクラスを含む外側の全てのクラス）とその supertype のどれかに `.class` が無いときも対象にする。同じ名前のメソッドがそのメンバーに生成されると、`import static` より先に選ばれるため。
      - 次の static の呼び出しと method reference は、対象にする。
        - 書かれた型名の型（`import static` では対象にする import の型）かその superclass のどれかに `.class` が無い場合（依存の jar にある場合を除く）。superclass や、書かれた型から宣言元までの間のクラスに static のメソッドが生成されると、そちらが選ばれ、呼び出し先が変わるため。
          - `import static` で対象にする import の型は、同じ名前を指定した import の型のうち宣言元かその子の型である。当てはまる型が無いときは、`*` の import の型のうち宣言元かその子の型を対象にする。
          - 例は、`class A implements I` が `of(Object)` を持ち、`class M extends A` に `of(String)` が生成され、`class D extends M` で `D.of("x")` を呼ぶ形。`M` と `I` の `.class` が欠けると診断になり、`I` だけが欠けるときは線が出る。
        - 式を通す `x.of("x")` と、クラスの中からの無修飾の `of("x")`
  - ほかの不採用の条件には広げず、対象外の不採用の呼び出しは後段の JavaParser の解決とバイトコード救済に進む。
  - 宣言元より上の型の `.class` だけが無い、一部だけビルドしたプロジェクトでは、生成されるメソッドが実際には無くても、正しい線が診断になる。
    - 上の型が interface だけの場合は、instance メソッドの呼び出しと、式を通すか無修飾の static の呼び出しが当たる。書かれた型名の型（`import static` では対象にする import の型）かその superclass に `.class` が無い場合は、static メソッドの呼び出しと method reference も当たる。
    - interface `I` を実装する `record R(int x) implements I` の `r.equals("x")` は、`I` の `.class` が無いと診断になる。`I` に `equals(String)` が生成されると選ぶ先が変わるため。
  - strict モードでは、診断が 1 件でも残ると解析が失敗してグラフを出さないため、失敗する解析が増える。`.class` がそろっていても、ローカルクラスに生成される field が後段を止める対象に当たると診断になり、解析が失敗してグラフを出さない。
- **制約**: 後段を止める対象に当たらない不採用の呼び出しは、JavaParser の解決とバイトコード救済に進む。
  - 後段の JavaParser かバイトコード救済が解決する呼び出しは、生成される overload が分からなくても、継承元のメソッドへの線を出す。
  - 生成される field に隠され得る外側のクラスの無修飾の field や、ローカルクラスに生成される field に隠される field を使う文は、文の全体で javac の結果を使わない。宣言元より上の superclass と interface のどれかに `.class` が無いメソッドの呼び出しと method reference を含む文も、同じく文の全体で javac の結果を使わない。
    - 条件式の中の lambda のように JavaParser が解決できない書き方では、同じ文の正しい線も消えて診断になる。
    - 匿名クラスの本体が 1 つの文に入る形では、本体の中の呼び出しが原因でも、外側の正しい線が診断になる。
  - `B` が `log` を宣言し、`class L extends B` に private の field `log` が生成され、外側のクラスにも同じ型の `log` がある形では、正しい線が診断になる。
    - `class M extends L` が `log` を使うと、呼び出し先は外側の `log` の型のメソッドだが、`.class` がそろっていても後段を止めて診断に残す。
  - 次の形では、生成されるメンバーを反映しない線や、誤った線が残る。
    - 呼び出し先のクラス自身に `.class` が無いと、生成される overload があっても、ソースのメソッドへの線を出す。
    - 宣言元より上の superclass と interface のどれかに `.class` が無いメソッドの呼び出しでも、戻り値を引数に渡す形は後段を止めないため、誤った線が残る。
      - 引数はたどらないため、`for (var r : List.of(a.make("x")))` のように引数に渡す形は止めない。
      - `a.list("x").forEach(l -> l.go("y"))` のように、型を省いた lambda の引数を受け手にする形も止めない。
    - 宣言元より上の superclass か interface の `.class` が依存の jar にあり、その型に生成されたメソッドがあるときは、宣言元のメソッドへの誤った線が残る。
    - 外側のクラスの無修飾の field が生成される field に隠され得る場合でも、引数に渡す次の形は後段を止めないため、誤った線が残る。ローカルクラスの `.class` にだけある field に隠される field を引数に渡す形でも、同じく後段を止めないため誤った線が残る。
      - `h.take(log)` の overload の選択
      - `Objects.requireNonNull(log).go("x")` のように、引数で型が決まる generic メソッドの結果
      - `logs.forEach(l -> l.go("x"))` の lambda の引数
    - 外側のクラスの無修飾の field（`log`）を継承しているとき、外側のクラスか、`log` を宣言した親クラスのどちらかに `.class` が無ければ、生成される field に隠され得ると判定しない。その形では、生成される field があると、継承した `log` の型への線が残る。
    - 内側のクラスの親が依存の jar にあり、その親に生成された `log` があるときは、外側のクラスの無修飾の field への誤った線が残る。
    - ローカルクラスの `.class` にだけある field が、囲むメソッドのローカル変数か引数を隠す形では、そのローカル変数の型への誤った線が残る。
    - 親クラスの private の生成 field で道を打ち切った後、別の道の途中の interface が同じ名前の field を宣言し直している形では、宣言元の field の型への誤った線が出る。
      - 例は、`interface J { Lg log = ...; }`、`interface J3 extends J { Lg2 log = ...; }`、private の `log` が生成される `class L implements J`。`class M extends L implements J3` の中で `log.go("x")` を呼ぶと、`J3.log` の `Lg2#go` ではなく `Lg#go` への線になる。
    - 古い `.class` がある交差型の受け手の呼び出し `z.f(...)` は、javac の索引が不採用にするが、後段は止めない。
      - JavaParser が解決できる書き方（`z.f("x")`、条件式の中でない lambda の `z.f(o.s())` など）では、JavaParser の解決が交差型の上限のクラスにあるソースのメソッドへの線を出す。条件式の外に書いた method reference（`return z::f;`、`Function<String, Object> h = z::f;`、`q.map(z::f)`）も、同じくソースのメソッドへの線を出す。
      - `.class` にだけある同じ名前の overload が annotation で生成されるメンバーのときは、ソースのメソッドへの線は誤りになる。消した後の古い `.class` のときは正しい線になり、解析からは区別できない。
      - JavaParser が解決できない書き方では、診断に残る。条件式の中に書いた lambda と method reference（`g != null ? g : o -> z.f(o.s())`、`g != null ? g : z::f`）が当たる。
    - 引数の型を決める側の `.class` も古いと、ソースの overload が受け取れない型に見え、`.class` にだけある overload への誤った線が出る。
      - 例は、Lombok の `@Getter` を付けた field の型を `String` から `int` に変えてコンパイルし直していない状態で `new Svc(bean.getX())` を解析する形。
      - ソースが `Svc(int)` で古い `.class` に `Svc(String)` が残っていると、`Svc(String)` への線が出る。コンパイルし直せば出ない。
    - ソースの overload も引数を受け取れる呼び出しは、javac の索引では不採用にし、JavaParser の解決とバイトコード救済に進む。
      - JavaParser がソースの overload への線を出すと、`.class` の overload が生成されたメンバーのときは誤った線になる。`.class` が古いときは正しい線になり、解析からは区別できない。
      - 例は、ソースに `Svc(Object)`、`.class` にだけ `Svc(String)` があるときの `new Svc("s")` で、`Svc(Object)` への線になる。
      - 同じ呼び出しを条件式の中の lambda に書くなど、JavaParser が解決できない書き方では診断に残る。
    - javac の索引が不採用にした呼び出しは JavaParser の解決に進む。JavaParser は、ソースの宣言が引数を受け取れない場合でも、ソースの側への線を出すことがある。
      - 例は、ソースが `static int key(int s)`、`.class` にだけ `static int key(String s)` があり、`Box<T>` の constructor が `Consumer<T>` を受ける形。`Box<String> b = new Box<>(Svc::key);` は、`key(int)` への線になる。
    - 継承元が欠けたクラスで、欠けた継承元に自身が宣言した入れ子の型と同じ名前の field があると、誤った線が出る。Java は式の先頭の名前を型より先に変数として解決するため。
      - 例は、`T` が自身の `static class H` を持ち、欠けた継承元に field `H` があるときの `H.u(...)` で、自身の `H` の `u` への線が出る。
    - `import static` した field は、生成される field に隠され得るかの規則でも、ローカルクラスの `.class` にだけある field の対象でも対象外で、誤った線が残る。
      - 例は、`import static a.Const.log;` した `log` を内側のクラスかローカルクラスで `log.go("x")` と使い、そのクラスに生成される `log` がある形。
    - `import static a.A.of;` した `of("x")` を、`S` を継承するクラス `U` で呼び、`S` に static の `of` が生成される形では、`S` の `.class` だけが欠けると、`A.of` への誤った線が出る。
    - `import static` で宣言元と継承の関係が無い型 `X` も取り込み、`X` かその superclass に同じ名前の static のメソッドが生成される形では、その `.class` が欠けると誤った線が出る。
      - `import static a.A.*;` と `import static a.X.*;` の形で、`A.of` への誤った線が出る。名前を指定した import を 2 つ書く形も同じである。
    - 書かれた型から宣言元までの途中のクラスの `.class` だけが欠け、宣言元より上の型の `.class` がそろう形では、生成されるメソッドがあっても宣言元のメソッドへの誤った線が出る。
      - 例は、`class A implements I` が `of(Object)` を持ち、`class M extends A` に `of(String)` が生成され、`class D extends M` で `D.of("x")` を呼ぶ形。`M` の `.class` だけが欠けると、`D.of("x")` は `A.of` への線になる。
    - 後段を止めた呼び出しが `publishEvent` のとき、呼び出しは診断に残るが、イベントを受け取るメソッドへの線は出る。受け手に別の型の field が生成されるときは、その線が誤りになる。
    - interface に生成されるメソッド（`.class` にだけあるメソッド）があり、引数の型が違う同じ名前のメソッドがソースにあると、誤った線が出る。`.class` がそろっていても起きる。
      - ソースのメソッドが呼び出しの引数を受け取れるとき、呼ばれる生成されたメソッドではなく、ソースのメソッドへの線になる。診断は出ない。
      - 当たる形は次のとおり。
        - 親の interface に生成されるメソッドがあり、子の interface のソースに同じ名前のメソッドがある形
        - 同じ interface に生成されるメソッドとソースのメソッドがある形。ソースのメソッドが `default` でも `abstract` でも同じである。
        - 生成されるメソッドを持つ interface を実装する class のソースに同じ名前のメソッドがある形
      - 例は、`interface I extends J` がソースで `default` の `d(Object)` を宣言し、`J` に `default` の `d(String)` が生成される形。`A implements I` の `a.d("x")` を呼ぶと、`J#d(java.lang.String)` ではなく `I#d(java.lang.Object)` への線になる。
      - ソースに同じ名前のメソッドが無ければ、誤った線は出ず、`JAVA_UNRESOLVED_SYMBOL` の診断になる。
      - 生成されるメソッドが class にある形でも、同じ class のソースに引数の数が同じで引数の型が違う `d(Object)` があると、`d(Object)` への線が診断なしで出る。
- **位置キーと宣言の結び付け**: 呼び出し位置は `(path, beginLine, beginColumn, endLine, endColumn, callKind)` で正規化する。
  - タブを展開せず、`this(...)` と `super(...)` の末尾のセミコロン差を JavaParser と揃える。
  - 呼び出し先が実ソースにあるときは、宣言位置で `SourceMethodIndex`（method、constructor、compact constructor）と結び付け、`methodId` は `BinaryNames` の規則を維持する。
  - 外部の型を継承する匿名クラス（`new HashMap<>() {}` など）は、親型の constructor を `AttributionResolver` へ通し、親の constructor への線を出さない。匿名クラスの `<init>()` への線は、[初期化子を置いた `<init>()` への線](#初期化子を置いた-init-への線)の規則で足す。
  - interface を実装する匿名クラスの生成は、JavaParser の解決を先に使い、解決できないときは javac の結果を使う。
    - javac の索引はこの生成を `java.lang.Object` の constructor に解決して scope の外として除外するため、そのままでは匿名クラスの constructor への線が出ない。
    - `new Object() {}` は JavaParser でも `java.lang.Object` の constructor に解決され、scope の外の除外になる。匿名クラスの `<init>()` への線は、[初期化子を置いた `<init>()` への線](#初期化子を置いた-init-への線)の規則でだけ出る。
    - 呼び出しの無い空の匿名クラスでは、interface を実装する `new Face() {}` には匿名クラスの constructor への線が出る。`new Object() {}` と、プロジェクトのクラスを継承する `new Base() {}` では匿名クラスの `<init>()` への線は出ず、`new Base() {}` では `Base` の constructor への線が出る。
    - 制約として、`new T() {}` の `T` が継承して見える member の interface を指し、外側のクラスに同じ名前の class がある形では、外側の `class T` の constructor への誤った線が出る。匿名クラスの `<init>()` への線は出ず、診断も出ない。
      - 例は、`class O` の中に `static class T {}`、`static class P { interface T {} }`、`static class Q extends P` がある形。`Q` の `void r() { new T() {}; }` では、`O$Q#r()` から `O$T#<init>()` への線になる。
  - enum の定数の本体に宣言が無い member を呼ぶときは、帰属型を決める受け手の型を enum にし、実装の候補を絞る受け手の制約は定数の本体のままにする。
    - member の宣言が、enum が継承する型（scope の外の interface を含む）にあるときも同じである。
    - 定数の本体の `this` はほかの定数にならないので、ほかの定数の override は実行されない。そのため候補に含めない。
  - 内側のクラスや匿名クラスから、外側のクラスが scope の外の型から継承した method を呼ぶときは、javac の結果を使うと外側のクラスに帰属する。
  - 解決した呼び出しに対しても、`DispatchCandidateEdgeEmitter`（SootUp と Spring DI の実装候補）と `CallableInvocationEdgeEmitter` を同じ規則で適用する。
  - symlink の `.java` では、javac が実体のパスを読むので、解析対象のパスに直してから索引を引く。同じ実体を 2 つのパスが指すとき、node のパスは解析対象をパスの順に並べて最初に来るものになる。
- **フォールバックと観測性**: javac の索引を構築できない環境（JRE、非対応 release、構築時の実行例外と `StackOverflowError`）では fatal にしない。
  - `JAVA_JAVAC_UNAVAILABLE` warning（`omission` なし）を出して JavaParser の解決と救済で継続する。
  - 見える範囲の索引だけが使えない context でも、context ごとに `JAVA_JAVAC_UNAVAILABLE` の warning を 1 件出し、解析は失敗にしない。message は、compile classpath に狭めた索引だけが使えないこと、理由、context id を含む。
  - `OutOfMemoryError` が実行例外に包まれて返った場合は、ラップを外して再送出する。
  - 位置が一致しない call site は JavaParser の解決へフォールバックする。stderr の `callSites=` 行に `javacMismatch=<N>`（全 context 利用不可時は `unavailable`）を出力する。
  - 一部の context だけ javac が利用不可のときは、`javacMismatch=<N>` に続けて `javacUnavailableContexts=<M>` を出力する。見える範囲の索引だけが使えない context は `javacUnavailableContexts` に数えない。
  - javac の索引に使うソースが UTF-8 として読めないときは、不正なバイトを `U+FFFD` に置き換えて読む。厳密な UTF-8 で読めるファイルは置き換えない。
    - 対象は、解析の対象と、javac が読むほかのソース（依存の context のソース、`exclude` で外したファイル）とする。
    - 権限などの I/O の失敗は対象にしない。
    - 依存として読むファイルのうち、置き換えて読み、かつ parse で ERROR が出たものは、スタブの差し込みと `.class` との突き合わせをせず、置き換えた文字列をそのまま javac に渡す。parser の回復で消えた宣言が `.class` にだけある宣言に見えて、呼び出しの線が消えるのを防ぐため。このファイルに生成されるメンバーがあると、そのメンバーへの呼び出しは解決できず、`JAVA_INCOMPLETE_ANALYSIS` で失敗することがある。
    - 理由は次のとおり。
      - 1 つのファイルで context の javac の索引を使えなくしないため。
      - JavaParser も同じ置き換えで読むので、呼び出しの位置が一致する。
    - 置き換えて読んだファイルごとに `JAVA_SOURCE_NOT_UTF8` の warning を出す。`omission` は付けないので、この warning だけでは解析は失敗しない。
      - 1 つのファイルを複数の context が読んでも、1 回の解析で 1 件にする。path の順に出す。
      - javac の索引のために読まなかったファイルには出さない。例は、javac の索引を作る前に利用不可と分かる context だけが読むファイル。
    - 制約は次のとおり。解析の全体が止まる最後の形を除き、置き換えの warning のほかに、誤りを示す診断が出ないことがある。
      - 置き換えた文字のために javac だけがコンパイルエラーにする箇所が呼び出しと同じ文にあると、javac の索引はその呼び出しを採用せず、JavaParser の解決に進む。JavaParser が overload を誤る形では、誤った線が出る。
        - 例は次のとおり。
          - 非 ASCII の 1 文字だけが違う 2 つの `case` の文字列が置き換えで同じになる形
          - Windows-31J の行コメントで「表」の直後に `u` がある形。不正な unicode escape になる。
      - Windows-31J の「表」のように 2 バイト目が `0x5C` の字が、文字列の閉じ引用符の直前にあると、閉じ引用符がエスケープされる。後ろのコメントの引用符などで文が閉じると構文の確認を通り、間にある呼び出しの線が出ない。間にあるのがメソッドの宣言のときは、ほかのファイルからの呼び出しが別の overload へ誤る。
      - 非 ASCII の `char` から作った定数は、置き換えで値が変わる。値で条件式の型が決まる式（`short` の変数と並べた `int` の定数など）では、型が変わり、別の overload へ誤った線が出る。
      - `exclude` したファイルは JavaParser の事前の確認を通らないので、識別子が UTF-8 でなくても解析が進む。そのファイルの型への呼び出しは、別の overload へ誤った線が出ることがある。
      - javac より前の JavaParser が `JAVA_PARSE_ERROR` で解析の全体を止める対象は次のとおり。
        - 識別子、package 名、型の名前に不正なバイトがある解析の対象のファイル
        - Windows-31J の一部の文字列と `char`。2 バイト目が `0x5C` の字が文字列の最後にある形などが当たる。

### 初期化子を置いた `<init>()` への線

クラスを作る呼び出しで、呼び出し先の constructor とは別に、そのクラスの初期化子を置いた `<init>()` が実行されると分かるときは、呼び出し元から `<init>()` への線を足す。  
対象の呼び出しは、`new`、`super(...)`、`this(...)`、`::new` である。  
ただし、`this(...)` を書くクラスにはソースの constructor が必ずある。  
ソースに constructor を書いたクラスは対象にしないため、`this(...)` から `<init>()` への線が増える例は無い。  
線を足すのは、その `<init>()` から線が 1 本以上出ているときだけにする。  
フィールドの初期化子と初期化ブロックの呼び出しは `<init>()` を呼び出し元にするが、生成の呼び出し先は親の constructor か `.class` の引数の constructor になる。  
線が無いと、初期化子の呼び出し先から `new` した場所まで呼び出し元をたどれない。

当てはまる形は次のとおり。

- 匿名クラスの生成
  - 親がプロジェクトのクラス、`Object`、interface、scope の外の型、constructor を解決できないクラスのどれでも同じ扱いとする。
  - 匿名クラスの番号はファイルをまたいで重なる。そのため、匿名クラスの生成式、初期化子、「初期化子の `<init>()` から線が出ているか」の判定は、同じファイルの匿名クラスどうしで結び付ける。
- ソースに constructor が無いクラスの、`.class` にだけある constructor の呼び出し

出力の扱いは次のとおり。

- ほかの線は変えない。
  - 匿名クラスの親の constructor への線も、`.class` の引数の constructor への線も残す。
- 重複は呼び出し式ごとに判定し、同じ呼び出し式が同じ呼び出し先に線を出しているときだけ足さない。
  - 同じ行に呼び出し式が 2 つあると、呼び出し元、呼び出し先、`callSite` が同じ線が 2 本になる。`viaLambda` と `viaMethodReference` は、それぞれの式の線に付く。
- 呼び出し先のクラスを後で走査することがあるため、全ファイルの走査の後に足す。
- 足した線で条件を満たす `<init>()` にも、同じ規則を当てる。
  - 匿名クラスの初期化子の中の匿名クラスが当たる。
- call site の台帳の外で出すため、`callSiteSummary` の件数は変わらない。
- `metadata` は経由の標識（`viaLambda`、`viaMethodReference`）を残し、`calleeOrigin` は付けない。
  - 足した線を区別する標識は付けない。
- 生成した member に隠され得る field で呼び出しを診断に残す形でも、匿名クラスの生成はソースから分かるため、匿名クラスの `<init>()` への線は出る。
  - `log.new Q() {...}` が当たり、`Q` の constructor への線は出ない。

`.class` に引数なしの constructor と引数のある constructor があるクラスでは、引数のある `new` から `<init>()` への線も出る。  
Lombok の `@NoArgsConstructor` と `@AllArgsConstructor` を併用するクラスが当たる。  
引数なしの constructor は呼ばれないが、同じ `methodId` の `<init>()` に初期化子を置くため、この線は認める。  
Lombok の `@Builder.Default` を付けたフィールドを除き、初期化子は実行される。  
`<init>()` が `@Builder.Default` の初期化子を実行するクラスは、この線の対象から外す。  
そのクラスの線の出し方は、[Lombok の `@Builder.Default` の初期化子の線](#lombok-の-builderdefault-の初期化子の線)にある。

制約は次のとおり。

- 本体を持つ enum の定数は、定数を作る呼び出し式がソースに無いため、定数の匿名クラスの `<init>()` への線が出ない。
- ソースに constructor を書いたクラスは、`<init>()` への線の対象にしない。
  - `.class` にだけある constructor からの線は、[`.class` にだけある constructor から初期化子の呼び出し先への線](#class-にだけある-constructor-から初期化子の呼び出し先への線)にある。
- 親のクラスが見つからない匿名クラスは、初期化子の呼び出しも解決できないことがある。
  - そのときは `<init>()` から線が出ないため、足さない。
- 2 つのファイルの匿名クラスが同じ `methodId` になると、node は 1 つになる。
  - 両方の初期化子に呼び出しがあるときは、1 つの `<init>()` から両方の線が出て、呼び出し元をたどると両方の生成式に届く。

### `.class` にだけある constructor から初期化子の呼び出し先への線

条件を満たすクラスでは、`.class` にだけある constructor から、インスタンスのフィールド初期化子と初期化ブロックの呼び出し先へ直接線を足す。  
初期化子のつなぎ方は、ソースに constructor があるかと、`<init>()` が Lombok の `@Builder.Default` の初期化子を実行するかで分かれる。  
ソースに constructor が無く、`<init>()` が `@Builder.Default` の初期化子を実行しないクラスは、[初期化子を置いた `<init>()` への線](#初期化子を置いた-init-への線)でつなぐ。  
ソースに constructor があるクラスと、`<init>()` が `@Builder.Default` の初期化子を実行するクラスは、`.class` の constructor から初期化子の呼び出し先へ直接つなぐ。

ソースに constructor があるクラスで `<init>()` への線で表すと、ソースの引数なしの constructor の本体が呼ぶメソッドまで、`.class` の constructor の呼び出し元につながる。  
`this()` で移る場合を除き、引数なしの constructor は実行されないため、初期化子の呼び出し先へ直接つなぐ。

線を足す条件は次のとおり。

- 次のどちらかのクラスである。
  - ソースに constructor が 1 つ以上あるクラス
  - ソースに constructor が無く、`<init>()` が `@Builder.Default` の初期化子を実行するクラス
- `.class` にだけある constructor が、呼び出し先になっている。

`this(...)` で始まる constructor も区別せず、classfile の本体を読まずに線を足す。  
`this(...)` が循環するとコンパイルエラーになるため、`this(...)` の移り先をたどると必ず初期化子を実行する constructor に着く。  
足す線は初期化子の呼び出し先への直接の線で、途中にある `this(...)` の移り先の constructor を省いた形になる。

足す線の扱いは次のとおり。

- インスタンスのフィールド初期化子と初期化ブロックから出る線を、ソースの constructor と同じ呼び出し先、`callSite`、`metadata` で、`.class` の constructor からも出す。
- dispatch の候補の線、lambda の中の呼び出し、走査の後に足す `<init>()` への線を含む。
- ソースの constructor の本体の呼び出しと、static の初期化子の呼び出し先は含まない。
- 全ファイルの走査の後に足す。
- `diagnostic` は複製せず、`callSiteSummary` の件数は変わらない。

制約は次のとおり。

- `.class` の constructor から `this(...)` の移り先の constructor への線は出ない。
  - そのため、初期化子の呼び出しを除き、移り先の constructor の本体の呼び出しには呼び出し元からたどれない。
- `.class` の constructor からは `super(...)` の線が出ないので、親クラスの初期化子の呼び出し先はたどれない。
  - ソースの constructor が `super()` を書かないときの、暗黙の `super()` と同じ動きである。
- Lombok の `@Builder.Default` を付けたフィールドの初期化子の線は、[Lombok の `@Builder.Default` の初期化子の線](#lombok-の-builderdefault-の初期化子の線)の規則に従う。

### Lombok の `@Builder.Default` の初期化子の線

対象は、型に `lombok.Builder` を付けたクラスの、`lombok.Builder.Default` を付けたフィールドとする。  
annotation の判定は型の解決で確認し、解決できないときは書かれた名前と import で判定する。

対象外は次のとおり。

- `@Builder` を constructor かメソッドに付けた形
  - Lombok が `@Builder.Default` を無視し、すべての constructor が初期化子を実行するため。
- `@SuperBuilder` を付けたクラス
  - 線の出し方は、`@Builder.Default` の無いフィールドと同じにする。

Lombok は `@Builder.Default` の初期化子を、名前が `$default$` で始まる static メソッドへ移す。  
`$default$` の後ろは、フィールド名か、`accessors.prefix`（`@Accessors(prefix)` と `lombok.config`）を除いた名前である。  
プロジェクトの classes output の `.class` で、このメソッドを呼ぶ constructor を、初期化子を実行する constructor とみなす。  
`.class` はあるがフィールドに対応する `$default$` メソッドが無いときは、そのフィールドを対象外として扱う。  
`import static lombok.Builder.*;` だけで取り込んだ `Default` は、Lombok が読まないので `@Builder.Default` とみなさない。

フィールドに結べる `$default$` の後ろの名前は、フィールド名と、prefix を除いた名前である。prefix の設定は読まない。  
prefix の除き方は Lombok に合わせる。prefix が文字で終わるときは、次の文字が小文字の位置では区切らず、除いた後の先頭の文字は小文字にする。  
メソッドとフィールドは、次のように対応させる。

- すべてのフィールドとメソッドを 1 対 1 に結ぶ組がちょうど 1 つのときは、その組にする。
- それ以外のときは、次の順で対応させる。
  - `$default$` の後ろがフィールド名と同じものを対応させる。
  - 残ったものは、prefix を除くと一致する相手が互いに 1 つだけのものを対応させる。

constructor からの線の出し方は次のとおり。

- 初期化子の呼び出し先への線は、初期化子を実行する constructor だけから出す。
  - ソースに書いた constructor と、生成された全引数の constructor からは出ない。
- `.class` にだけある実行する constructor からは、その constructor が呼び出し先になっているときに線を出す。
- ソースに constructor が無く、`<init>()` が `@Builder.Default` の初期化子を実行するクラスでは、引数のある呼び出しから `<init>()` への線を足さない。
  - 代わりに、普通の初期化子の呼び出し先へは、`.class` の constructor から直接線を足す。
  - 引数のある `new` からは、`@Builder.Default` の初期化子の呼び出し先に届かず、普通の初期化子の呼び出し先には届く。

builder の `build()` を通る線は、`呼び出し元 -> builder の build() -> 初期化子の呼び出し先` の形で出す。  
`build()` から初期化子の呼び出し先への線は、呼び出しが見つかったかに関係なく足す。  
呼び出し元から `build()` への線は、見つかった呼び出しだけに足す。  
全ファイルの走査の後に足し、`$default$` の付く名前は出力に出さない。  
規則は次のとおり。

- builder のメソッドは、クラスの `.class` が持つ member class のメソッドのうち、本体が `$default$` を呼ぶものとする。
  - メソッド名は `build` に限らず、`buildMethodName` で指定した名前も含む。
  - Java 10 以前向けの `.class` では、synthetic の accessor を経由して `$default$` を呼ぶ 1 段をたどる。
- 呼び出し元からの線の対象は、javac の索引が解決した呼び出し先がこのメソッドである呼び出しとする。
- builder の `build()` の node は `project-bytecode` の node とし、`ownerSourceLocation` は `@Builder` のクラスを指す。
- 呼び出し元から `build()` への線の `metadata` は、`calleeOrigin: "project-bytecode-member"` と、呼び出し元の `viaLambda` と `viaMethodReference` を持つ。
- `build()` から初期化子の呼び出し先への線は、初期化子の線と同じ `callSite` と `metadata` を持つ。
- 初期化子に呼び出しが無いときは、`build()` の node も線も足さない。
- builder のクラスをソースに書いた形では、呼び出し元からの線は生成 member の経路が出すため、重ねて足さない。

値を指定した `build()` と `toBuilder().build()` は、実行時には初期化子を実行しないが、線を出す。  
どの呼び出しが値を指定するかは静的に決められないことがあるため、この形でも線を出し、`diagnostic` は出さない。

`.class` が無いときと読めないときは、annotation で決める。  
ソースに書いた constructor からは線を出さない。  
`<init>()` からは、次のどちらかのときだけ線を出す。

- `@NoArgsConstructor` があり、`access = AccessLevel.NONE` でない。
- `@RequiredArgsConstructor` があり、必須の field が無く、`access = AccessLevel.NONE` でもない。
  - 必須の field は、static でない field のうち、`final` か非 null のもので、初期化子の無いものと `@Builder.Default` を付けたものである。
  - `final` には、型の annotation で `final` になる field を含む。`@NonFinal` を付けた field は除く。
    - 型に `@FieldDefaults` があるときは、`makeFinal = true` のときだけ `final` になる。
    - 型に `@FieldDefaults` が無いときは、`@Value` で `final` になる。
  - 非 null は、Lombok 1.18.46 が非 null とみなす annotation で判定する。
    - `lombok.NonNull` のほかに、`org.springframework.lang.NonNull` と `org.jetbrains.annotations.NotNull` などを含む。
  - 名前が `$` で始まる field は数えない。

ソースに constructor があるクラスでも、この `<init>()` が生成されるときは、`<init>()` の node を足し、`@Builder.Default` の初期化子の呼び出し先への線を出す。

`build()` からの線は出ない。

終了コード、`diagnostic`、`callSiteSummary` の件数は、この規則で変わらない。  
線と台帳の区分には合わない箇所がある。  
ソースの constructor に帰属した初期化子の呼び出しは、線を出さなくても `emitted` のままになる。  
builder のクラスがソースに無いとき、`build()` の呼び出しは `external-target` の除外のままになるが、線を出す。

制約は次のとおり。

- `.class` がソースより古いと、`.class` の内容で判定するため、線が誤るか欠ける。
  - 線の誤りや欠けを知らせる診断は出ない。
- ビルド済みでも、次の形では、診断なしで初期化子の呼び出し先の呼び出し元が 0 件になる。
  - `@SuperBuilder` を `@Builder` に変えて、ビルドし直していない。
  - builder のクラスの `.class` だけが無いか読めず、ソースに `build()` の呼び出しが無い。
  - 手で書いた `build()` をソースから消して、ビルドし直していない。
- `$default$` のメソッドとフィールドの対応が 1 つに決まらないフィールドは、`@Builder.Default` の無いフィールドと同じ扱いになる。
  - 例は、`.class` が `$default$x` を持ち、ビルドし直していないソースに `@Builder.Default` の `mX` と `aX` がある形である。
- prefix を使うクラスでは、新しい `.class` でも対応が 1 つに決まらず、2 つのフィールドの対応が入れ替わることがある。
  - 例は、`@Accessors(prefix = "m")` のクラスの `@Builder.Default` の `mMX` と `mX` である。`.class` の名前は `$default$mX` と `$default$x` になり、prefix が `mM` の場合と区別できない。
  - この例では、`mX` が `mMX` のメソッドに対応するため、constructor からの線が誤ることがある。`build()` からの線は、両方の初期化子の呼び出し先に出る。
- javac の索引が使えないとき（`JAVA_JAVAC_UNAVAILABLE`）と、javac の結果を使わない呼び出しでは、呼び出し元から `build()` への線が出ない。
- 呼び出し元の無い `build()` は、呼ぶコードが無いのか、解析が呼び出しを見つけられなかったのかを、多くの形で区別できない。
- `.class` が無いと、`build()` からの線は出ない。
  - 引数なしの constructor が初期化子を実行しない `@Builder` のクラスで、`build()` を呼ぶコードが無いと、診断なしで初期化子の呼び出し先の呼び出し元が 0 件になる。`@Value`、`@Data`、`@AllArgsConstructor` を併用したクラスも、この形に当たる。
- `.class` が無く、ソースの constructor もあるクラスでは、生成される `<init>()` から普通の初期化子の呼び出し先への線は出ない。
- `.class` が無いと、`@RequiredArgsConstructor` などが生成する引数のある constructor からの線は欠ける。
- `lombok.config` の `lombok.fieldDefaults.defaultFinal` は読まない。`.class` が無いと、この設定で `final` になる field を必須に数えず、生成されない `<init>()` から線が出ることがある。
- `@SuperBuilder` のクラスでは、`build()` から初期化子の呼び出し先に届かず、初期化子を実行しない constructor から線が出る。
- `$` を含む名前のクラスでは、呼び出し元の `build()` の呼び出しを解決できないことがある。
- 普通の初期化子のフィールドの呼び出し先には、`build()` から届かない。

手で書いた `build()` が `$default$` のメソッドを呼ばない形では、その `build()` は初期化子を実行しないので、呼び出し元が 0 件になるのが正しい。

### solver の層での bytecode member の合成

scope の中のソースの型を solver が解決するとき、同じ context の classes output にしかない一意な callable member（Lombok などの生成 member）を、解決の時に合成する。  
call site が駆動する救済（生成 member の索引）だけでは、式の型の伝播（chained call、stream の連鎖）をたどれないためである。

- 合成の対象は classes output にしかない member だけで、ソースの宣言と、ソースを優先する帰属の規則に影響しない。
- 合成した member の出力は、bytecode にだけある member と同じ契約（定義の位置の省略と owner の metadata）に従う。
- generic の戻り値は、classes output の Signature 属性から実際の型引数を復元する。
- Signature がない member、読めない member、型変数は、erasure（Object）へ落とし、解析は失敗させない。

合成と救済を選ぶ境界は次のとおり。

- 型名を scope にする static call は、instance member を合成も救済もせず、未解決として完全性の gate に残す。
  - 偽の edge を防ぐためである。
- member の候補は、owner の class の classfile が project の所有する classes output にある場合だけ採る。
  - 対象は自分の context と、**依存をたどった範囲の project の output** である。

### AST への member の注入

solver を経由する合成は、TypeSolver を通らない解決の流れには働かない。  
働かないのは次のとおり。

- 同じ compilation unit の中の参照。
  - 自分の class の getter を `this` か暗黙の scope で呼ぶ形、同じ file の local 変数の receiver、switch の selector が当たる。
- solver の内部で parse した AST から直接作られる宣言

実環境で最も多い未解決は、「entity 自身のメソッドの中から、自分の class の生成 getter を呼ぶ」形である。  
そこで、生成 member の宣言そのものを、parse した後の AST へ注入して補う。  
注入する先は、解析の対象の parse の結果と、solver の内部の parse の結果の両方である。  
ADR: [bytecode の member への救済は、型の根拠がある受け手にだけ行う](../../../../../../../../../../adr/type-propagation-receiver-rescue.md)

注入の対象と除外は次のとおり。

- 対象は class の宣言と enum の宣言にする。
  - JavaParser の AST への生成 member の注入では、interface に生成 member が付かないとみなして対象の外にする。record も、accessor が言語仕様で暗黙に宣言されるため対象の外にする。
- 言語仕様が暗黙に宣言する member は注入しない。
  - enum の values と valueOf、javac の暗黙の default constructor と同じ形のものが当たる。
- class には、bytecode にだけある constructor（@AllArgsConstructor など）も注入する。
  - ただし、同じ arity のソースの宣言がない一意なものだけにする。
- 同じ名前と同じ arity が bytecode の上に複数ある member は、曖昧なので注入しない。
  - 合成と同じ一意性の規則である。
- ソースに書けない匿名と local の class の名前（`$` と数字）が、owner か member の型に現れる場合は注入しない。
- 注入するときに型の解決は行わない。
  - solver への再入を防ぐためである。
  - 型は classfile の descriptor と Signature の名前をそのまま書き下す。

注入した宣言は「解決のための標識」で、ソースの宣言としては扱わない。

- caller として walk しない。
  - 呼び出された場合は、bytecode にだけある member と同じ出力の契約（定義の位置の省略、owner の metadata、calleeOrigin）で emit する。
- owner の型が scope（include と exclude を適用した後）の外なら、external-target として除く。
  - fatal にしない。
- field initializer の caller の帰属（帰属先の constructor の集合）は、注入の前のソースの宣言で数え、注入で変えない。
- walk する AST の first pass の索引は、どれも注入の前の AST で作る。
  - 索引は、inventory、宣言の索引、entry point、event listener、callable、source method、Spring DI である。
  - ただし、索引が行う型の解決は solver の内部の注入済みの AST を参照しうるため、「注入の影響が first pass に一切現れない」ことまでは保証しない。

external の artifact にだけある同じ名前の class の member は、project の bytecode として救済しない。  
「solver の層での bytecode member の合成」の節の origin の検証による。  
依存の project の output は、classpath の形（Gradle の model は依存の project を jar として返すことがある）によらず、model の依存の関係から解決する。  
SootUp の入力は、project が所有する output を external の jar より先に登録し、同じ名前の class は project の bytecode を優先する。

依存の context のソースの型が持つ生成 member（Lombok の constructor や getter など）の cross-module の呼び出しも、救済の対象にする。  
採る境界は依存の project の output を含む。

### Spring の Bean の候補の選択

Spring の ApplicationContext は起動せず、次の静的な規則だけを実装する。

1. 注入の型へ代入できる Bean を、型の階層から列挙する。
2. 注入点に直接の `@Qualifier("value")` がある場合は、Bean の側の qualifier value、Bean 名、alias のどれかが `value` と一致する候補だけを残す。
   - custom qualifier meta-annotation、generics qualifier、`@Resource` は対象の外にする。
3. 残った候補が 1 件なら `unique` にする。
   - ただし、条件アノテーションの付いた候補は `ambiguous` にする。
4. 候補が複数件なら、条件アノテーションのない `@Primary` の候補がちょうど 1 件の場合だけ、その候補を `unique` にする。
   - 唯一の `@Primary` が条件付きの場合は、条件が偽のときに他の候補が選ばれる可能性を残すため、全候補を残して `ambiguous` にする。
   - `@Primary` が 0 件か複数件の場合も、全候補を残して `ambiguous` にする。
5. 候補が 0 件なら unresolved にする。
   - 既知の runtime-provided のマーカーに当たる場合だけ、理由を `runtime-provided` に置き換える。
   - 代入できるかの判定に使う ancestor の収集は best-effort にし、解決できない ancestor があっても、解決済みの ancestor を捨てない。
   - 1 つの未解決の external の基底のために、workspace の interface への代入可能性が失われないようにするためである。

Bean 名は次の規則で導く。

- stereotype の class は、annotation の `value` が空でなければその値を使う。
  - 省略したときは、simple class name に `java.beans.Introspector.decapitalize` と同じ規則を当てる。
- `@Bean` の method は、`name` か `value` に明示された名前を、Bean 名と alias として持つ。
  - 省略したときの Bean 名は method name にする。
- Bean の class か `@Bean` の method に直接付けた `@Qualifier("value")` を、qualifier value として持つ。

### parse、resolution、call の完全性

全対象の Java の file を、workspace からの相対 path の決定順で、graph の record を出力する前に parse pre-flight する。  
1 件でも失敗したら、`JAVA_PARSE_ERROR` を出力して非ゼロで終了する。  
この record は、`message` の 1 つの文字列に、最初に失敗した file の workspace からの相対 path、適用した language level、parser の message を含める。  
parser が問題の位置を返すときは、parser の message の前に位置を付ける。  
parser の message は加工せずに含める。  
この record は `sourceLocation`、`metadata`、`details` を持たない。  
部分的な parse の mode は v1 では提供しない。  
pre-flight の AST は file ごとに捨て、成功した後のふつうの解析で再び parse する。

solver の前に、resolution と独立した visitor で、call を inventory にする。  
対象は、各 call expression、method reference、constructor invocation、initializer call である。  
`CallSiteId` は、次の値を canonical な順で連結した内部の identity で、Protocol へは出力しない。

- lexical site key: workspace からの相対 path、開始と終了の line、column、AST の call kind からなる。
- semantic caller method ID

全 call は、内部の outcome ledger で、次のどれか 1 つへ終端しなければならない。

- `emitted`: valid な edge を出力した。
- `excluded`: `external-target` か `lift-excluded-package` の列挙済みの理由に当たる。
- `diagnostic`: allowlist にある resolution failure として、候補と理由を持った。

未知の `RuntimeException` と `LinkageError` を広く捕まえて、diagnostic へ落とさない。  
allowlist の外の resolver の failure は、`JAVA_INTERNAL_ERROR` の request fatal にする。  
1 つの call の symbol、edge、ledger の更新は原子的に行い、中途半端な record を出さない。

call site に属さない次の失敗も、outcome ledger とは別の内部の ledger に、call site の外の欠けとして記録する。

- メソッドか constructor の宣言の resolve の失敗。その宣言の node を出さず、reason を `unresolved-declaration` にする。
  - 同じ宣言を複数の箇所から記録しても、1 件にまとめる。
  - 宣言は、path と、宣言の開始の行と列で識別する。同じ行に並ぶ overload も別の宣言として数える。
  - 開始の位置を持たない宣言は識別できないので、まとめずに記録ごとに 1 件と数え、`sourceLocation` を省く。
- first pass の Spring DI の索引で起きた例外。その file の索引を見送り、reason を `spring-di-index-failed` にする。

Spring DI の注入点の候補が 0 件のときは、この欠けに数えない。  
宣言型への edge が残り、graph から edge が欠けないためである。

initializer の call は、意味論に合わせて展開する。  
instance initializer と field initializer は各 constructor の caller へ、static initializer は `<clinit>` の caller へ展開する。  
展開した後の各 call は、独立した `CallSiteId` として数える。

ソースにない生成 member は、call site から要求された member だけを、project の bytecode member の index で探す。  
index は、generator に固有の annotation の名前に依存せず、compile の classes output の signature、owner、kind を扱う。

- ソースだけにある member は `sourceLocation` を持つ。
- bytecode にだけある member は `sourceLocation` を省略する。
  - 代わりに `methodSymbol.metadata` へ、`declarationOrigin: "project-bytecode"`、`sourceAnchor: "owner-type"`、`ownerSourceLocation` を持つ。
  - 対応する edge は `calleeOrigin: "project-bytecode-member"` を持ち、Graph は nested な metadata を deep copy する。
- 索引の対象の外は次のとおり。
  - owner の source type が scope の中にない生成 type の全体と、source の call site から直接参照されない JVM の内部の member である。

すべての救済の後にも、primary diagnostic outcome か call site の外の欠けが残ることがある。  
このとき、何も指定しなければ成功の graph を返さず、`JAVA_INCOMPLETE_ANALYSIS` の request fatal にする。

- 未解決の call は内部の `CallSiteId` の順で並べるが、ID そのものは Protocol へ出力しない。
- 各共通の `error.details` には、source location、元の diagnostic の code と message、opaque な metadata を自己完結の形で含める。
  - opaque な metadata が持つのは、reason、call kind、判明済みの target、candidate である。
  - この内容は、top-level の metadata の total と reasonCounts と一致させる。
- call site の外の欠けは、未解決の call の後に、path、開始の行、開始の列、reason、target の順で並べる。
  - opaque な metadata が持つのは、reason、判明済みの target（宣言の名前）、例外のクラスの名前である。
  - total と reasonCounts には、この欠けも数える。
- `silentOmission` は常に 0 でなければならない。
- `JAVA_INCOMPLETE_ANALYSIS` の失敗後は、不足している入力（classes の有無、`.class` の有無、どこにも無い import 先の package）を調べる。
  - 該当する項目があれば、不足した入力と次の操作の案内を `error.message` の末尾へ追加する。
  - `code`、`details`、`metadata` は変えず、絶対パスや workspace 外のディレクトリ名を含めない。
  - 自分の classpath、自分の classes の出力、自分または到達できる依存先のソースのどれかを読めなかった context では、package 不足の案内を出さない。ほかの context の案内と classes の案内は残る。
  - 解析の対象から外した source root のファイルが構文の誤りか、parse で stack が足りないときは、ディレクトリ名を package として補う。package の宣言とディレクトリが合わないファイルでは、ある package を「無い」と誤って案内することがある。
  - 案内の生成で実行時の例外が起きたときは、すべての案内を省いて元の `JAVA_INCOMPLETE_ANALYSIS` を送出する。解析の失敗を `diagnostic` や `JAVA_INTERNAL_ERROR` へ変えない。

### 解析の stack が足りないとき

`StackOverflowError` が解析の外へ出たときは、`JAVA_STACK_OVERFLOW` の `error` の record を 1 件だけ出し、終了コード 1 で失敗する。  
`allowIncompleteAnalysis=true` でも失敗する。  
深いファイルだけを飛ばして続ける動きは無い。  
飛ばしたファイルへの呼び出しが、診断なしで欠けることがあるため。

`error` の record の `message` には、式か構文の入れ子が深すぎて解析の stack が足りないことと、stack の大きさを書く。  
1 つのファイルの parse か call site の一覧づくりの間に起きたときは、`message` に workspace からの相対パスを付ける。  
対象は pre-flight、1 周目と 2 周目の parse、call site の一覧づくりとする。一覧づくりは、引数の型の解決で別のファイルも読む。  
ほかの段では原因のファイルが確かでないので、相対パスを付けず、`message` は入れ子の深さが原因だと言い切らない。  
stderr には何も足さず、stack trace も出さない。  
そのため、どこで stack が足りなくなったかは分からない。

javac の索引の構築中に起きた `StackOverflowError` は、`JAVA_JAVAC_UNAVAILABLE` の warning にし、JavaParser の解決で解析を続ける。  
javac の中で起きたものは `IllegalStateException` に包まれて届き、索引の側の走査で起きたものは包まれずに届く。  
どちらも同じ扱いにする。  
型の名前と違うファイルにある型を調べる処理で、包まれて届いたものは、その項のとおり、別名なしで索引を作る。  
`OutOfMemoryError` などのほかの `Error` は捕まえない。

制約は次のとおり。

- 落ちる境目は無くならず、深い方へ動く。
- 境目の近くでは、`JAVA_STACK_OVERFLOW` より先に次の扱いになることがある。境目の近くの結果は、実行ごとに変わることがある。
  - 呼び出しごとの `StackOverflowError` の隔離（未解決の診断と `JAVA_INCOMPLETE_ANALYSIS`）
  - javac の索引の失敗（`JAVA_JAVAC_UNAVAILABLE` の warning）
  - 1 周目と 2 周目で隔離の有無が変わり、呼び出し元の id が食い違うことによる `JAVA_INTERNAL_ERROR`
- 型の解決が無限に再帰する入力では、stack が大きい分、時間と使うメモリが増える。
- `JAVA_INTERNAL_ERROR` は、`exclude` した深いファイルの型を参照するときにも起きる。

### 未解決を許して結果を返す（opt-in）

`metadata.allowIncompleteAnalysis` が `true` の場合、primary diagnostic か call site の外の欠けが残っても request を fatal にしない。  
このときは、解決済みの edge と明示の除外を含む graph を成功として公開する。

- graph が部分的であることは隠さない。
  - 残った primary diagnostic と call site の外の欠けは、検出した時点で streaming 済みである。
    - その record は、`JAVA_UNRESOLVED_SYMBOL` の warning の `diagnostic` である。
- stderr の call-site summary（`callSiteSummary`）には、終端の種別と理由ごとの集計を常に出力する。
  - 集計は `emitted`、`excluded[...]`、`diagnostic[...]`、call site の外の欠けの `gap[...]` である。
- `silentOmission == 0` の不変条件は、緩和したときも保つ。
- デフォルト値は `false` にし、fatal にする挙動をデフォルトに置く。

この flag が変えるのは、完全性の gate の判定のタイミングだけである。  
outcome ledger の分類のロジック、帰属の意味論、emit される edge の正しさ（推測による偽の edge の禁止）には影響しない。

### 救済と除外の分類が当たる範囲

呼び出し先は、まず `analysis/javac` の呼び出し先索引を引く。  
対象は method call、`new`、`this(...)` と `super(...)`、method reference、constructor reference とする。  
javac が利用できないとき、位置が一致しないとき、または後段を止めない不採用のときは、JavaParser の解決へ進む。  
生成されるメンバーを知れないために後段を止める呼び出しは、JavaParser の解決と bytecode の救済に渡さず `JAVA_UNRESOLVED_SYMBOL` の diagnostic にする。  
ただし、その呼び出しが `publishEvent` のときは、イベントを受け取るメソッドへの線は別に出る。  
JavaParser の解決にも失敗した call site では、bytecode の救済と `external-target` の除外の分類を試みてから diagnostic にする。  
outcome ledger の 3 つの終端と帰属の意味論は、method call と同じものを当てる。

匿名クラスと、本体を持つ enum の定数は、workspace のソースの宣言の索引に登録する。  
そのため、受け手の型が匿名クラスか定数の本体の型になる呼び出し（その本体の中の、受け手を書かない呼び出しや `this` の呼び出しなど）は、解決できなくても scope の外の除外にしない。  
匿名クラスと定数の本体の member は、bytecode の救済の先にしない。  
ソースの宣言が 1 つに決まっても edge を出さず、未解決の diagnostic にする。  
`project-bytecode` の node にもしない。

制約として、javac の結果を使えないとき、匿名クラスの生成式を直接受け手にした呼び出しと `var` の変数に入れてから呼ぶ形では、受け手の型が匿名クラスではなく生成式に書いた親の型になる。  
生成式を直接受け手にした呼び出しの例は `new Object() { void go() {} }.go()` である。  
親の型が scope の外なら `external-target` の除外になり、diagnostic が残らず、strict モードでも成功する。  
親の型が scope の中なら、未解決の diagnostic になる。

enum の定数の本体に型の違う同名の method や field の宣言がある呼び出しと method reference は、javac を使えるときは javac が選ぶ宣言に結び付く。  
javac の結果を使わない呼び出しでは、JavaParser の解決と、失敗したときの救済および除外の分類を使う。

JavaParser の解決が失敗したとき、enum の定数の本体に直接ある次の呼び出しと参照は未解決の diagnostic にする。  
括弧で囲んだ `this` と `this.r` も対象に含め、定数の本体の中の匿名クラスやローカルクラスの `this` は対象外にする。

- 修飾のない `this` を受け手にする method の呼び出し（`this.f()`）と method reference（`this::f`）は、救済せず未解決の diagnostic にする。
  - JavaParser はこの `this` を enum 自身の型にするため、救済すると定数の本体の method への呼び出しや参照が enum の同じ名前の method に向く。
- 定数の本体と enum の両方に同じ名前の field があるときの `this.r.m()` と `this.r::m` は、救済も `external-target` の除外もせず、未解決の diagnostic にする。
  - JavaParser はこの `this.r` を enum の field の型にするため、そのまま分類すると enum の field の型への線になるか、external として除外される。
  - 定数の本体にだけ field がある `this.r.m()` は、定数の本体の bytecode の field の型で補って救済でき、一意な member への線が出る。

JavaParser の解決に成功したときは、定数の本体の `this` 自身を receiver とする `this.f()` と `this::f`、および暗黙の `this` で呼ぶ `f()` に限り、囲む enum を receiver の型にする。  
このとき JavaParser の結果をそのまま使う。  
`this.field.f()` は field の型を使い、継承階層の外からの static import は宣言型を使う。

制約として、javac の結果を使わない呼び出しでは、定数の本体が enum と同じ名前の method か field を型を変えて宣言していても、enum の側に結び付くことがある。  
JavaParser が enum の宣言や enum の field の型で解決に成功したときは、その結果がそのまま使われる。  
解決に失敗した後の分類でも、`this` を付けない `r.m()` や、`var t = this; t.f()` のような `this` の型から決まる受け手には、この制約が残る。

名前付きのクラスの救済では、救済先の宣言型、名前、erasure の引数型が一致する宣言がソースにあるかで出力を分ける。

- ソースに宣言があるときは、ソースの宣言の node と通常の edge を出力する。
  - 対象は method と、ソースに明示した constructor。record の compact constructor を含む。
  - node には `sourceLocation` があり、`declarationOrigin` は無い。`entryPoint` は通常の宣言と同じ。
  - edge には `calleeOrigin` が無い。`viaLambda` と `viaMethodReference` は通常の edge と同じ。
  - method の edge は `dispatch` を持ち、constructor の edge は持たない。
  - method の呼び出しには、通常の解決と同じ規則で実装の候補の edge を足す。`static` と `super` の呼び出しには足さない。
- ソースに宣言が無いときは、`project-bytecode` の node と `calleeOrigin: "project-bytecode-member"` の edge を出力する。
  - 生成された member、暗黙の constructor、enum の `valueOf` などが当たる。

制約として、引数の型を解決できない宣言はソースの宣言の索引に登録できない。  
そのため、ソースに宣言があっても `project-bytecode` の形で出力する。

JavaParser 内部の `StackOverflowError` を隔離した後の救済に限り、次の条件で救済を見送り未解決の diagnostic として残す。

- method の救済と method reference の救済では、owner とその継承階層（superclass と interface）を確認する。
  - 同じ名前で同じ引数数または可変長引数の別型 overload があるときは救済せず、external の除外にも進まない。
  - `java.lang.Object` 以外の継承先を classpath から引けないときも同様である。
- constructor の救済では、classfile に隠れた引数を持ちうる型は失敗の種類を問わず救済せず未解決の diagnostic として残す。
  - 対象は static でない内部クラス、ローカルクラス、匿名クラス、enum である。
  - classfile の constructor には外側のインスタンス、捕捉したローカル変数、enum の名前と番号が入るため、ソースの引数数とずれて別の constructor に一致する。
  - 最上位のクラス、static な入れ子クラス、暗黙に static になる型（interface や annotation のメンバークラス、入れ子やローカルの record）は救済の対象のままにする。
- `StackOverflowError` を隔離した後の constructor の救済では、owner に可変長引数の競合する constructor があるとき、または owner を classpath から引けないときも救済しない。

### 呼び出し元の型が分からないとき

javac の結果を使えず、JavaParser の解決にも失敗した呼び出しは、次の順で分類する。  
どれも classfile と確定した AST だけを根拠にし、推測による型付けは行わない。

1. 受け手の型が取れれば、その型を owner にして、project の bytecode の一意な member へ救済する。
   - 受け手の型は、静的な型か、暗黙の this では囲む型である。
   - method の呼び出しで静的な型が取れないときは、単純名か `this.field` の受け手を、囲む型の bytecode の field の型で補う。method reference では補わない。
   - 同じ名前の local の宣言（parameter とパターン変数を含む）が囲む member にある単純名は、field の型で補わない。
2. 救済できず、受け手の型がソースの宣言の索引にないときは、`external-target` の除外にする。
   - method reference では参照先の型、`super(...)` と `this(...)` では owner の型を使う。
3. どれにも当たらなければ、未解決の diagnostic にする。

呼び出しの連鎖の型を前にたどって復元すること、起点をさかのぼる external の判定、lambda の parameter の external の判定は行わない。  
型を推測する規則の層は持たず、連鎖の型は javac の索引と JavaParser の解決で決める。

method reference の候補は、SAM の引数の数で選ぶ。  
引数の数は、関数型インタフェースの型の宣言から求める。  
SAM の引数の数を推論できない method reference は、救済せず diagnostic に残す。  
候補の列挙は owner の classfile が宣言する member に限られ、継承した overload を検証できない。  
そのため、宣言の上で名前が一意であることを、参照先が一意である根拠にできない。

### framework 由来の暗黙の呼び出しの解決

framework が実行時に起動する呼び出しを、ソースの上の根拠（アノテーション、型、AST）がある範囲で解決する。  
解決できないものは diagnostic に残し、`silentOmission == 0` を保つ。  
ADR: [framework 由来の暗黙の呼び出しを、Protocol の schema を変えずに metadata で表す](../../../../../../../../../../adr/framework-implicit-calls-in-metadata.md)

#### entry point の分類

対象のアノテーションを付けたメソッドを framework の entry point として分類し、`methodSymbol.metadata.entryPoint`（検出したアノテーションの FQN の配列）で標識する。  
entry point の意味は「framework が直接起動しうるメソッド」で、caller の edge の有無とは独立している。  
例えば `@EventListener` のメソッドは、イベントの edge で caller の edge を持ちうるが、framework が起動するものでもあるため標識する。  
edge は作らず、擬似の caller の node も合成しない。  
付けるのは caller の探索の終端の根拠だけである。

対象の集合は、次の FQN を既知の集合として明示して列挙する。

- ライフサイクル
  - `org.springframework.scheduling.annotation.Scheduled`
  - `javax.annotation.PostConstruct`、`jakarta.annotation.PostConstruct`
  - `javax.annotation.PreDestroy`、`jakarta.annotation.PreDestroy`
- イベント: `org.springframework.context.event.EventListener`、`org.springframework.transaction.event.TransactionalEventListener`
- Web（すべて `org.springframework.web.bind.annotation` の下）
  - `RequestMapping` と、Spring が提供する composed（`GetMapping`、`PostMapping`、`PutMapping`、`DeleteMapping`、`PatchMapping`）
  - `ExceptionHandler`、`ModelAttribute`

利用者が定義した合成アノテーション（meta-annotation）は、1 段だけたどって検出する。  
次はどれも検出の対象の外にし、診断も出さない（制約）。

- 2 段以上の入れ子
- 型の level の mapping のアノテーション。
  - メソッドの level だけを対象にする。
- nested か local に宣言された合成アノテーション
- 合成アノテーションの利用側の FQN を、型の解決でも import の復元でも得られない場合

#### イベントの edge

起点は `publishEvent` の呼び出しの call site にする。  
対象は、receiver の静的な型が `org.springframework.context.ApplicationEventPublisher` か、その subtype（`ApplicationContext` など）の場合である。  
receiver を省略した暗黙の this は、囲む型が subtype のときに含める。  
この call site から、引数の静的な型とその型の階層に合う `@EventListener` と `@TransactionalEventListener` のメソッドへの edge を作る。  
caller は call site を囲むメソッドにし、`provenance` には `spring-event` を積む。

確度は、broadcast の意味論（合う listener がすべて実行される）を前提に決める。  
無条件の listener への edge は、複数でも各々を確定（`resolution: unique`）にする。  
次の場合は `ambiguous` に落とす。

- 条件アノテーションの付いた listener。
  - `conditional` と `conditionTypes` で表す。
- generics を使うイベントの型の突合で、過剰に一致しうる listener（型変数、型引数の付いた parameter）。
  - 突合を raw type の一致で近似するための制約である。
  - 実行時の条件ではないため、`conditional` と `conditionTypes` は付けない。
  - ADR: [framework 由来の暗黙の呼び出しを、Protocol の schema を変えずに metadata で表す](../../../../../../../../../../adr/framework-implicit-calls-in-metadata.md)
- listener の annotation の `condition`（SpEL）属性を持つ listener と、`@TransactionalEventListener` の transaction phase への依存。
  - broadcast の確定性が成り立たないため実行時の条件として扱い、`conditional: true` と `conditionTypes` を付ける。

突合の対象の listener は、candidate の再対応付けと同じく、publisher の context から依存をたどった範囲の context に限る。  
対象は単一の引数のメソッドの形だけにし、`classes` 属性と引数 0 の形は対象の外にする。  
この対象の外には診断を出さない。  
イベントの edge は javac の呼び出し先索引より先に JavaParser の静的な型で出すため、後段を止めた `publishEvent` の呼び出しでも、イベントを受け取るメソッドへの線は出る。

#### callable invocation

functional interface の invocation site から、渡された callable の実体への edge を作る。  
method reference は参照先のメソッドへ、lambda は定義した側の囲みメソッドへ張り、`viaCallableInvocation: true` でふつうの呼び出しと区別する。  
lambda の本体は独立した node にしない。  
囲みメソッドへの edge は、「invoker はそのメソッドの中で定義されたコードを実行する」の意味である。

静的に追う範囲は、次のものに限る。

- 使う位置から見える local 変数を経由するもの。
  - 宣言は、使う位置から外へスコープを辿り、囲む member の境界までで最初に見えるものを採る。兄弟の block の宣言と、使う位置より後ろの宣言は採らない。
  - lambda か method reference を直接 initializer に持ち、再代入がない場合だけにする。
  - 再代入は、宣言のスコープの中で、宣言より後ろにある同じ名前への代入で判定する。
- workspace のメソッドの functional interface の parameter への、引数渡し 1 段

invocation の対象は、receiver が単純名（parameter か local）の SAM の呼び出しに限る。  
functional interface は、抽象メソッドがちょうど 1 個の interface にし、chain の途中の receiver は対象の外にする。  
callee は、依存をたどった範囲の context にある workspace のメソッドに限る。external への method reference は張らない。

次はどれも対象の外にする。

- constructor を実体とする callable（constructor reference、constructor の中の lambda）
- interface か抽象の宣言を越えて渡された callable。
  - 写像は静的な宣言のメソッドの単位で行うため、実装のメソッドの中の invocation と突合しない。
- 可変長の引数の位置へ渡した callable と、constructor の引数（`new X(...)`）を経由する受け渡し
- field を経由する受け渡しと、多段の受け渡し。
  - diagnostic に残す。

追えなかった SAM の invocation は、受け渡しの形（field、写像なし、追えない local）によらず、`JAVA_CALLABLE_UNRESOLVED`（info、advisory）で観測できるようにする。  
複数の call site から異なる callable が渡る場合は、invocation site を根拠（callSite）として、各 callable への edge を全部並べる。  
同じメソッドの中の local の lambda では caller と callee が同じ self edge になるが、`viaCallableInvocation` の標識でふつうの再帰と見分けられる。

invocation site が外部のライブラリの中にある場合（`stream.map(...)` など）は、workspace の中に call site がないため、outcome ledger の対象の外で、診断も出さない。  
silent omission には当たらない。  
lambda の本体の中の呼び出しそのものは、`viaLambda` の帰属で edge になっているためである。

関数型 interface の呼び出し追跡の索引（`CallablePassIndex`）は、渡す側の呼び出しと参照先を JavaParser だけで解決する。  
javac が別の宣言を選ぶと、追跡の線と呼び出しの線が指す method が合わないことがある（制約）。

## Interface

### 読む値

- `analysisRequest.metadata` の `classpath`、`javaLanguageLevel`、`javaPreview`、`allowIncompleteAnalysis`
  - 型と必須の条件は [Protocol への写像の文書](../protocol/DesignDoc.md#metadata-契約) にある。

### 出す値

- `diagnostic` と `error` の code
  - 例は、`JAVA_SOOTUP_UNAVAILABLE`、`JAVA_MISSING_JAR`、`JAVA_PARSE_ERROR` である。
  - ほかに、`JAVA_INCOMPLETE_ANALYSIS`、`JAVA_INTERNAL_ERROR`、`JAVA_CALLABLE_UNRESOLVED` などがある。
  - 一覧は [Protocol への写像の文書](../protocol/DesignDoc.md#diagnostic--error-code-体系) にある。
- stderr の `callSiteSummary`: 終端の種別と理由ごとの集計

## Verification

テストの観点は、[Java Analyzer の Design Doc の Verification](../../../../../../../../DesignDoc.md#verification) にある。

SootUp か Analyzer の JDK を上げるときに確認することは、[tech-stack.md の Upgrade Checks](../../../../../../../../../../context/tech-stack.md#upgrade-checks) にある。

## Open Questions

なし。
