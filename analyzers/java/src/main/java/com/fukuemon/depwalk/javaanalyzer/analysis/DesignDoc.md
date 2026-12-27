---
type: feature-design
title: "Java Analyzer: 解析エンジン"
description: 型の解決、bytecode member の補完、Spring DI、完全性の gate、型伝播救済、暗黙の呼び出し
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

持つものは次のとおり。

- `user.save()` の `user` が何型かを決める方法（型の解決）
- ソースに現れない Lombok の生成メソッドを解く方法（bytecode member の合成と注入）
- interface を越える呼び出しで、実装クラスの候補を絞る方法（Spring DI）
- 解決できなかった呼び出しの扱い。
  - 救済するか、未解決として結果を失敗にするか。
- framework が実行時に起動する暗黙の呼び出しの解決

持たないものは次のとおり。

- source root と classpath の決め方。
  - [discovery の文書](../discovery/DesignDoc.md) が持つ。
- 解決の結果を Protocol の record へ写す規則（methodId、帰属型、metadata、code）。
  - [Protocol への写像の文書](../protocol/DesignDoc.md) が持つ。

## Design

### 型の解決

JavaParser（AST の解析）と SymbolSolver（型の解決）を使い、次の 4 種類の `TypeSolver` をこの順に登録する。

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

`JAVA_SOOTUP_UNAVAILABLE` で続けられる fallback は、pre-flight を通った入力について、次の 4 つに限る。

- SootUp が class file を解釈できないか、索引にできない。
- 自動 discovery の model から来た classes output がまだ作られていない。
- 明示の方式で、自分の project の classes output そのものが classpath に指定されていない。
- model から来た compile classpath のうち、workspace の中の project の依存の build output が、build されておらず存在しない。

この 4 つでは、対象と原因を diagnostic に出力し、JavaParser の結果だけでソースだけの解析を続ける。  
workspace の中の build されていない entry を除いても、依存の project の source root が solver へ入るため、型の解決は依存の context のソースが補う。  
model の取得は task を実行しないため、fresh checkout ではこの欠落がふつうの状態である。

次の 2 つの欠落と読み取り不能は `JAVA_MISSING_JAR` の fatal にし、fallback しない。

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

### javac 呼び出し先索引による解決

呼び出し先は、`analysis/javac` の呼び出し先索引を先に引く。  
対象は method call、`new`、`this(...)` と `super(...)`、method reference、constructor reference とする。  
JavaParser と javac の結果が違うときは、javac の結果を使う。  
javac が使えないとき、呼び出しの位置が合わないとき、javac が不採用にしたときは、JavaParser の解決と、失敗したときのバイトコード救済と除外の分類に進む。  
javac の結果を使う処理の中で出た例外は捕まえず、解析の失敗にする。  
ADR: [Java の呼び出し先の特定に javac の Compiler Tree API を追加し、JavaParser と併用する](../../../../../../../../../../adr/adopt-javac-compiler-tree-api.md)

- **起動と非実行の境界**: context ごとに `ToolProvider.getSystemJavaCompiler()` を `-proc:none` と空の `-processorpath` で起動する。
  - `getClassLoader` で対象 classpath のクラスローダーを返さないことで、annotation processor と javac plugin のどちらも実行しない。
  - 生成 member スタブ化のための parse でも同じ起動オプションと file manager を使う。
  - 言語レベルは context の設定から `--release`（および対応時は `--enable-preview`）へ写像する。
- **生成 member のメモリ内スタブ補完**: ソースに無い生成 member は、自 context と到達可能な依存 context の `classesOutputs` の `.class` から読む。
  - 宣言スタブをメモリ上の `JavaFileObject` に差し込んで javac に渡す。依存のソースは、javac がパッケージを一覧したときに、そのファイルをまとめてスタブ化する。
  - interface、annotation 型、ローカルクラスとその member の型には、スタブを差し込まない。
  - スタブを差し込まない型の `.class` にだけあるメソッドは、同じ名前の宣言がソースに無くても記録し、記録に当たる呼び出しを javac 索引で不採用にする。constructor は、ローカルの型（ローカルクラス、ローカルの record と enum、それらの member の型）のうち明示の constructor を持つ型を記録の対象にする。
    - `.class` の constructor の数がソースの側の constructor の数より多い場合に記録し、その型の constructor の呼び出しを引数の数によらず javac の索引で不採用にする。
    - `.class` の側は synthetic の constructor を数えない。ソースの側は javac がソースから作る constructor（record の canonical constructor など）も数える。
    - 引数の数ではなく constructor の数を比べるのは、ローカルクラスの constructor が捕捉した値の引数を `.class` に持ち、引数の数がソースとずれるため。
    - 明示の constructor を持たない型には、この記録をしない。
  - 同じ名前のメソッドがソースに無いときは、引数数が同じ生成メソッドが複数あってもすべてスタブ注入して javac に選ばせる。
  - ソースに同じ名前で引数数が競合する宣言があり `.class` に別型の宣言があるときは、`.class` 側をスタブにしない。interface や annotation 型を含め、`analyze()` 後の erasure 型を `.class` と比較する。宣言の位置は、型ごとに 1 回の走査で得る。古い `.class` や単純名一致の別型置換を見つけたら、対象型・名前・引数数を記録して javac 索引で不採用にする。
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
    - 継承元が欠けた内側のクラスからの無修飾の field か型を使う。
  - 不採用の文で型を推論した変数は、信用しない変数にする。
  - checked 例外の未処理は不採用の根拠から外す。抽象メソッドの未実装は該当クラスと下位型上の未実装抽象メソッド名と同じ呼び出し・method reference を不採用にする。
- **呼び出し先の不採用**: 次の呼び出しと field を使う式は採用せず、文の単位の規則に従う。
  - 古い `.class` か書けないメンバーの記録に当たる呼び出し。受け手が型変数か交差型のときは全ての上限の型を調べる。囲んでいるクラスのメンバーでない無修飾の static メソッドは、名前が合う static import（`*` を含む）の型も調べる。static import した field を使う式は、import した型の書けない field も調べる。
  - `.class` が無いソースの型を通る呼び出しと field の参照。`.class` が無い型は、annotation で生成されるはずのメンバーが分からないため、選んだメンバーより適したものがあるかを判定できない。
    - 対象はソースのある型だけにし、外部 jar と JDK の型は対象外にする。
    - 継承したメソッドか field を選んだとき、受け手の型と、その supertype（class と interface）のうち宣言元の supertype でない型のどれかに `.class` が無い場合は採用しない。受け手が型変数か交差型のときは全ての上限の型を対象にし、生成した入れ子の型が途中にあってもその先の型を調べる。
    - 無修飾の呼び出しで、選んだクラスより内側の囲んでいるクラスか、その supertype に `.class` が無い場合は採用しない。static import で選んだときは、全ての囲んでいるクラスを調べる。
    - 明示の constructor を持つクラスに `.class` が無い constructor の呼び出しは採用しない。`this(...)`、`super(...)`、匿名クラスの親の constructor、constructor の method reference を含む。
    - static import した型にも、同じ規則を使う。
    - 匿名クラスと enum の定数の本体は、自分の `.class` の有無を確認しない。親の型を確認する。
    - field を使う式が当たったときは、呼び出しと同じく、文の全体を不採用にする。
- **制約**: 文と呼び出し先の不採用で javac の索引から外れた呼び出しは、JavaParser の解決とバイトコード救済に進む。
  - 後段の JavaParser かバイトコード救済が解決する呼び出しは、生成される overload が分からなくても、継承元のメソッドへの線を出す。
  - 次の形では、生成されるメンバーを反映しない線や、後段の解決による誤った線が残る。
    - 呼び出し先のクラス自身に `.class` が無いと、生成される overload があっても、ソースのメソッドへの線を出す。
    - 宣言元より上の superclass と interface に `.class` が無い形は調べない。
    - 無修飾の field は、継承した field だけを調べる。内側のクラスに `.class` が無く、生成される field が外側のクラスの field を隠す形は調べない。
    - 古い `.class` がある交差型の受け手の `z.f(...)` は、javac の索引で不採用にして後段へ進んでも、バイトコード救済が誤った線を出す。
- **位置キーと宣言の結び付け**: 呼び出し位置は `(path, beginLine, beginColumn, endLine, endColumn, callKind)` で正規化する。
  - タブを展開せず、`this(...)` と `super(...)` の末尾のセミコロン差を JavaParser と揃える。
  - 呼び出し先が実ソースにあるときは、宣言位置で `SourceMethodIndex`（method、constructor、compact constructor）と結び付け、`methodId` は `BinaryNames` の規則を維持する。
  - 外部の型を継承する匿名クラス（`new HashMap<>() {}` など）は親型の constructor を `AttributionResolver` へ通し、不要な constructor edge を出さない。
  - interface を実装する匿名クラスの生成（`new Object() {}` を含む）は、JavaParser の解決を先に使い、解決できないときは javac の結果を使う。javac の索引はこの生成を `java.lang.Object` の constructor に解決して scope の外として除外するので、匿名クラスの constructor への線が出なくなる。
  - enum の定数の本体に宣言が無い member を呼ぶときは、帰属型を決める受け手の型を enum にし、実装の候補を絞る受け手の制約は定数の本体のままにする。
    - member の宣言が、enum が継承する型（scope の外の interface を含む）にあるときも同じである。
    - 定数の本体の `this` はほかの定数にならないので、ほかの定数の override は実行されない。そのため候補に含めない。
  - 内側のクラスや匿名クラスから、外側のクラスが scope の外の型から継承した method を呼ぶときは、javac の結果を使うと外側のクラスに帰属する。
  - 解決した呼び出しに対しても、`DispatchCandidateEdgeEmitter`（SootUp と Spring DI の実装候補）と `CallableInvocationEdgeEmitter` を同じ規則で適用する。
  - symlink の `.java` では、javac が実体のパスを読むので、解析対象のパスに直してから索引を引く。同じ実体を 2 つのパスが指すとき、node のパスは解析対象をパスの順に並べて最初に来るものになる。
- **フォールバックと観測性**: javac の索引を構築できない環境（JRE、非対応 release、構築時の実行例外）では fatal にしない。
  - `JAVA_JAVAC_UNAVAILABLE` warning（`omission` なし）を出して JavaParser の解決と救済で継続する。
  - `OutOfMemoryError` が実行例外に包まれて返った場合は、ラップを外して再送出する。
  - 位置が一致しない call site は JavaParser の解決へフォールバックする。stderr の `callSites=` 行に `javacMismatch=<N>`（全 context 利用不可時は `unavailable`）を出力する。
  - 一部の context だけ javac が利用不可のときは、`javacMismatch=<N>` に続けて `javacUnavailableContexts=<M>` を出力する。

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
  - 対象は自分の context と、**model の project の依存の関係で到達できる依存の project の output** である。

### AST への member の注入

solver を経由する合成は、TypeSolver を通らない解決の流れには働かない。  
働かないのは次の 2 つ。

- 同じ compilation unit の中の参照。
  - 自分の class の getter を `this` か暗黙の scope で呼ぶ形、同じ file の local 変数の receiver、switch の selector が当たる。
- solver の内部で parse した AST から直接作られる宣言

実環境で最も多い未解決は、「entity 自身のメソッドの中から、自分の class の生成 getter を呼ぶ」形である。  
そこで、生成 member の宣言そのものを、parse した後の AST へ注入して補う。  
注入する先は、解析の対象の parse の結果と、solver の内部の parse の結果の両方である。  
ADR: [receiver の型は、型根拠を保つ型伝播の救済層で導く](../../../../../../../../../../adr/type-propagation-receiver-rescue.md)

注入の対象と除外は次のとおり。

- 対象は class の宣言と enum の宣言にする。
  - interface には生成 member が付かず、record は accessor が言語仕様で暗黙に宣言されるため、対象の外にする。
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
`CallSiteId` は、次の 2 つを canonical な順で連結した内部の identity で、Protocol へは出力しない。

- lexical site key: workspace からの相対 path、開始と終了の line、column、AST の call kind からなる。
- semantic caller method ID

全 call は、内部の outcome ledger で、次のどれか 1 つへ終端しなければならない。

- `emitted`: valid な edge を出力した。
- `excluded`: `external-target` か `lift-excluded-package` の列挙済みの理由に当たる。
- `diagnostic`: allowlist にある resolution failure として、候補と理由を持った。

未知の `RuntimeException` と `LinkageError` を広く捕まえて、diagnostic へ落とさない。  
allowlist の外の resolver の failure は、`JAVA_INTERNAL_ERROR` の request fatal にする。  
1 つの call の symbol、edge、ledger の更新は原子的に行い、中途半端な record を出さない。

call site に属さない次の 2 つの失敗も、outcome ledger とは別の内部の ledger に、call site の外の欠けとして記録する。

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
- 索引の対象の外は 2 つある。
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
  - 案内の生成で実行時の例外が起きたときは、すべての案内を省いて元の `JAVA_INCOMPLETE_ANALYSIS` を送出する。解析の失敗を `diagnostic` や `JAVA_INTERNAL_ERROR` へ変えない。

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
javac が利用できないとき、位置が一致しないとき、または javac が不採用にしたときは、JavaParser の解決へ進む。  
JavaParser の解決にも失敗した call site では、次の bytecode の救済と `external-target` の除外の分類を試みてから diagnostic にする。  
outcome ledger の 3 つの終端と帰属の意味論は、method call と同じものを当てる。

匿名クラスと、本体を持つ enum の定数も、workspace のソースの宣言の索引に登録する。  
そのため、匿名クラスと定数の本体の中の解決できない呼び出しは、scope の外として除外せず、救済か未解決の diagnostic の対象にする。

匿名クラスと enum の定数の本体の member を bytecode の index で救済したときは、名前付きのクラスとは出力を分ける。  
匿名クラスと定数の本体の member はソースに宣言があるため、`project-bytecode` の node や `calleeOrigin: "project-bytecode-member"` の edge にはしない。  
救済先がソースの宣言の 1 つに決まるときだけ、`sourceLocation` を持つそのソースの宣言の node への edge にする。  
edge の `dispatch` は、宣言が static なら `static`、それ以外は `virtual` にする。  
method reference では edge に `viaMethodReference: true` も付ける。

救済しない条件は次のとおり。

- 同じ名前で引数の数が同じか可変長引数を持つ、型の違う method が、匿名クラスや定数の本体か、enum 自身と supertype を含む継承元にあるときは、救済しない。
  - 呼び出し先が 1 つに決まらないため、未解決の diagnostic として数える。
  - JavaParser の解決が失敗した後に method の戻り値から後続の呼び出しの receiver の型を復元するときも、この一意性の判定を適用する。決まらないときは型の復元と external の判定を止め、未解決の diagnostic として残す。
- 継承元の解決に失敗したとき（isolable な解決の失敗、または継承元の型宣言を取得できないとき）も救済しない。
  - 未知の RuntimeException と LinkageError は競合として扱わず伝播させる。

enum の定数の本体に型の違う同名の宣言がある `this.f()` と `f()` は、javac を使えるときは javac が選ぶ宣言に結び付く。  
javac の結果を使わない呼び出しでは、JavaParser の解決と救済を使う。  
このとき、enum の定数の本体にある修飾のない `this`（括弧で囲んだ式を含む）は、JavaParser の解決が失敗した後の救済と型の復元に限り、囲む enum ではなく定数の匿名クラスとして扱う。  
`this` の呼び出し、`this::method`、`this.field` を対象にし、`E.this` と入れ子の匿名クラスやローカルクラスの `this` は対象外にする。  
JavaParser の解決に成功したときは、定数の本体の `this` 自身を receiver とする `this.f()` と `this::f`、および暗黙の `this` で呼ぶ `f()` に限り、囲む enum を receiver の型にする。  
このとき JavaParser の結果をそのまま使う。`this.field.f()` は field の型を使い、継承階層の外からの static import は宣言型を使う。  
定数の本体が enum と同じ名前の method か field を引数の型や field の型を変えて宣言していると、`this` の有無にかかわらず enum の側に結び付くことがある。  
この制約は、javac の結果を使わない呼び出しにだけ残る。

名前付きのクラスの救済は、出力の形（`project-bytecode` の node と `calleeOrigin: "project-bytecode-member"` の edge）を変えない。  
ただし、JavaParser 内部の `StackOverflowError` を隔離した後の救済に限り、次の条件で救済を見送り未解決の diagnostic として残す。  
chain の途中の link で `StackOverflowError` が起きた場合も同じである。

- メソッドの救済、chain の前進解決、総称型の前進導出では、owner とその継承階層（superclass と interface）を確認する。
  - 同じ名前で同じ引数数または可変長引数の別型 overload があるときは救済せず、external の除外にも進まない。
  - `java.lang.Object` 以外の継承先を classpath から引けないときも同様である。
- constructor の救済では、classfile に隠れた引数を持ちうる型は失敗の種類を問わず救済せず未解決の diagnostic として残す。
  - 対象は static でない内部クラス、ローカルクラス、匿名クラス、enum である。
  - classfile の constructor には外側のインスタンス、捕捉したローカル変数、enum の名前と番号が入るため、ソースの引数数とずれて別の constructor に一致する。
  - 最上位のクラス、static な入れ子クラス、暗黙に static になる型（interface や annotation のメンバークラス、入れ子やローカルの record）は救済の対象のままにする。
- `StackOverflowError` を隔離した後の constructor の救済では、owner に可変長引数の競合する constructor があるとき、または owner を classpath から引けないときも救済しない。

### 呼び出し元の型が分からないとき

receiver の型を取れない call は、次の順で分類を試みてから diagnostic にする。  
どれも classfile と確定した AST だけを根拠にし、推測による型付けは行わない。

1. **chain の前進の解決**: receiver の chain の各 link を、project の bytecode の候補の戻り値の型（descriptor と generic Signature から来る）で前進して解決する。
   - owner の型を復元できたら、ふつうの救済と external の分類を当てる。
   - 候補が一意でない link、primitive や配列の戻り値、project の外の classfile の link では前進しない。
   - 暗黙の this の link は、囲む型で補う。
   - 型の分からない単純名は、確定した AST の initializer か、囲む型の bytecode の field の型で補う。
   - initializer は、使う位置から外へスコープを辿り、最初に見える local の宣言から採る。兄弟の block の宣言と、使う位置より後ろの宣言は採らない。辿るのは、囲む member の境界までである。
   - field の型で補うのは、囲む member の中に、同じ名前の local の宣言（parameter とパターン変数を含む）が位置によらず 1 つもない場合に限る。上の「見える」宣言の判定とは別の、より広い判定である。
   - 宣言を探す規則は、parameter とパターン変数を宣言として返さない。これらが field を shadowing しているときに、field の型で誤って判定する（false exclusion）のを避けるためである。
2. **起点をさかのぼる external の判定**: 前進して解決できない場合、chain、変数の initializer、`this.field` をさかのぼって、最初に静的な型が取れる起点を探す。
   - その型が scope の外（ソースの宣言の索引にない）なら、`external-target` の除外へ分類する。
   - 起点が scope の中の型か暗黙の this の場合と、起点の型も取れない場合は、保守的に diagnostic に残す。
   - 単純名の起点の field の型での補完には、規則 1 と同じ、同じ名前の local の宣言のチェックを当てる。
3. **lambda parameter の規則**: receiver が lambda parameter の場合、lambda が代入される変数の宣言の型が scope の外なら、`external-target` へ分類する。
   - 宣言の型は、functional interface の型そのものである。
   - lambda を直接 method の引数に渡す形（unqualified な static import を経由するものを含む）は、external の判定の根拠にしない。
   - 受け手の method の receiver の型や static import の元の class は、lambda parameter が実際に instantiate される型とは独立した情報だからである。
   - external な受け手でも scope の中の型の parameter を取りうるため、diagnostic に残す。

SAM の arity を推論できない method reference は、救済せず diagnostic に残す。  
候補の列挙は owner の classfile が宣言する member に限られ、継承した overload を検証できない。  
そのため、宣言の上で名前が一意であることを、参照先が一意である根拠にできない。

### 型伝播救済層

型伝播救済層は、「呼び出し元の型が分からないとき」の分類の規則を広げ、solver が失敗したときに receiver の式の型を段階的に導いて、bytecode の救済へつなぐ。  
導く手段は次の 3 つで、どれも classfile と確定した AST を根拠にし、推測による型付けは行わない。  
ADR: [receiver の型は、型根拠を保つ型伝播の救済層で導く](../../../../../../../../../../adr/type-propagation-receiver-rescue.md)

1. **local 変数の宣言と初期化子**: receiver が local 変数（var の宣言を含む）のとき、宣言の型か初期化子の式の解決した型から、receiver の型を導く。
   - 宣言は、規則 1 の initializer と同じく、使う位置から外へスコープを辿って最初に見えるものを採る。
2. **chain link の generic signature**: 規則 1（chain の前進の解決）の適用を広げる。
   - bytecode の generic Signature が型引数を持つ場合は、型引数を伝播して要素の型を復元する。
   - JDK のコレクション、Stream、Optional、Map の link は、classfile の Signature と等価な「宣言済みの generic の意味論の固定表」で伝播する。
3. **lambda parameter の functional interface の型引数**: lambda parameter の型を、lambda が渡された先の receiver の要素の型（手段 2 で復元した型引数）から導く。

手段 2 の固定表の適用の範囲は次のとおり。

- `Collectors.toMap` と 1 引数の `groupingBy` の結果の Map と、bound method reference の適用を含む。
- Map の意味論は、明示して列挙した JDK の Map の型に限って当てる。
  - 名前のパターンでは判定しない。
    - 列挙にない型は導かないだけで、誤って導くことはない。
- downstream collector の付いた `groupingBy` の値の型は導かない。
  - 値の型が downstream に依存し、固定表では確定できないためである。
- project の bytecode にない型への unbound method reference は導かない。
- `java.lang.Object` は owner の根拠にしない。
  - 型変数、raw、欠落の erasure と見分けが付かないため、既存の前進の解決と同じ規則で打ち切る。
- **変位を持つ型引数（`?`、`? extends X`、`? super X`）は、generic をあきらめて erasure へ落とす。**
  - chain の型の導出でも、要素の型の根拠にしない。
  - 境界の型だけを見ると変位が消え、`List<? super Foo>` を `List<Foo>` として扱ってしまう。
  - この差は overload の選択を変えるため、誤った edge になる。

JavaParser が「型引数を Object へ落とした部分的な成功」の解決の結果を返す chain では、解決の結果を捨てずに手段 2 の導出とマージし、劣化した型引数だけを補う。  
解決済みの erasure と導出の erasure が食い違う場合は、解決の結果を正とする。

SAM の arity も、functional interface の bytecode から導く（例: `java.util.function.Function#apply` は arity 1）。  
これで、arity の推論の失敗による救済のスキップは減る。  
ただし、宣言の上で名前が一意であることを根拠にした救済はしない。

型伝播救済層は、「呼び出し元の型が分からないとき」の規則と同じ分類の段階に組み込む。

- 手段 2（chain link の generic signature）は、規則 1（chain の前進の解決）の適用の拡大である。
- 手段 3（lambda parameter の型引数）は、規則 3（lambda parameter の規則）の前段の型の導出である。

solver が解決できない method の呼び出しは、次の順で救済と分類を試みる。

1. receiver の型が取れれば、その型を owner にして project の bytecode の一意な member へ救済する。
   - receiver の型は、receiver の静的な型か、暗黙の this では囲む型である。
   - 静的な型が取れないときは、囲む型の bytecode の field の型で補う。
2. 救済できず、receiver の型がソースの宣言の索引にない場合は、`external-target` の除外へ分類する。
3. receiver の型が取れない場合は、規則 1（chain の前進の解決）で owner の型を導く。
4. 規則 1 で導けない場合は、手段 1〜3 を 1 回の generic の前進の導出でまとめて行い、owner の型を導く。
5. 導いた owner の型がソースの宣言の索引になければ `external-target` へ分類し、あればその型で bytecode の救済を試みる。
6. まだ分類できず、receiver の型が取れていない場合は、規則 2 か規則 3 で `external-target` に当たるかを判定する。
7. どれにも当たらなければ、diagnostic に残す。

手段 1〜3 は別々の段にならず、規則 1 の後の 1 つの段で動く。  
次の図は、この順と、各段から救済、除外、diagnostic へ分かれる先を示す。

```mermaid
flowchart TD
    Fail["receiver 型が解決できない call"] --> Owner{"receiver 型が取れる?<br/>(静的型 / 囲む型 / bytecode の field 型)"}
    Owner -- "取れる" --> Direct["receiver 型を owner に bytecode 救済"]
    Direct -- "救済できない" --> OwnerScope{"receiver 型は scope 内?"}
    OwnerScope -- "scope 外" --> Ext["external-target 除外"]
    OwnerScope -- "scope 内" --> D["diagnostic に残す"]
    Owner -- "取れない" --> R1["規則 1: chain の前進解決"]
    R1 -- "導出できない" --> M123["手段 1〜3: generic の前進導出<br/>(local 変数 / generic 型引数 / lambda parameter)"]
    R1 -- "型を導出できた" --> Forward{"導いた owner は scope 内?"}
    M123 -- "型を導出できた" --> Forward
    Forward -- "scope 外" --> Ext
    Forward -- "scope 内" --> ForwardRescue["導いた owner で bytecode 救済"]
    ForwardRescue -- "救済できない" --> R23
    M123 -- "導出できない" --> R23["規則 2 / 規則 3: 起点遡及と lambda parameter の external 判定"]
    R23 -- "起点か宣言型が scope 外" --> Ext
    R23 -- "external と判定できない" --> D

    Direct -- "救済できた" --> Rescue["bytecode 救済の edge"]
    ForwardRescue -- "救済できた" --> Rescue
```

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

突合の対象の listener は、candidate の再対応付けと同じく、publisher の context から Gradle の依存で到達できる context に限る。  
対象は単一の引数のメソッドの形だけにし、`classes` 属性と引数 0 の形は対象の外にする。  
この対象の外には診断を出さない。

#### callable invocation

functional interface の invocation site から、渡された callable の実体への edge を作る。  
method reference は参照先のメソッドへ、lambda は定義した側の囲みメソッドへ張り、`viaCallableInvocation: true` でふつうの呼び出しと区別する。  
lambda の本体は独立した node にしない。  
囲みメソッドへの edge は、「invoker はそのメソッドの中で定義されたコードを実行する」の意味である。

静的に追う範囲は、次の 2 つに限る。

- 使う位置から見える local 変数を経由するもの。宣言は、「呼び出し元の型が分からないとき」の規則 1 と同じく探す。
  - lambda か method reference を直接 initializer に持ち、再代入がない場合だけにする。
  - 再代入は、宣言のスコープの中で、宣言より後ろにある同じ名前への代入で判定する。
- workspace のメソッドの functional interface の parameter への、引数渡し 1 段

invocation の対象は、receiver が単純名（parameter か local）の SAM の呼び出しに限る。  
functional interface は、抽象メソッドがちょうど 1 個の interface にし、chain の途中の receiver は対象の外にする。  
callee は、到達できる context の workspace のメソッドに限る。external への method reference は張らない。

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
