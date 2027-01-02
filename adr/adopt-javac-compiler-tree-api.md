# Java の呼び出し先の特定に javac の Compiler Tree API を追加し、JavaParser と併用する

## Context

JavaParser の SymbolSolver だけでは解決できない呼び出しが公開されている Java プロジェクトに残る。  
JavaParser の型の推論を規則で補うと、書き方ごとに規則を増やし続ける必要がある。  
また、JavaParser は overload の選択を誤ることや、enum の定数の本体で enum の側の宣言に結び付けることがある。  
Lombok などが生成する member に同じ名前・同じ引数数の overload があるケースや、可変長引数・三項演算子内の method reference と lambda などで解決の限界がある。  
javac の呼び出し先索引を先に使うと、コンパイラの解決に一致する。

Java Analyzer は JDK 上で動作するため、外部の jar を増やさずに標準の `jdk.compiler`（`com.sun.source`、`javax.tools`、`javax.lang.model`）を利用できる。

## Decision

JavaParser による AST 走査・Spring 解析・呼び出し台帳を維持したまま、呼び出し先の特定に javac の Compiler Tree API を追加して併用する。

- **併用と解決の順序**: JavaParser による AST 走査と型の解決を継続しつつ、呼び出し先は javac の呼び出し先索引を先に引く。
  - 対象は method call、`new`、`this(...)` と `super(...)`、method reference、constructor reference とする。JavaParser と javac の結果が違うときは、javac の結果を使う。
  - 例外として、interface を実装する匿名クラスの生成（`new Object() {}` を含む）は、javac より先に JavaParser の解決を使う。
  - javac が使えないとき、呼び出しの位置が合わないとき、javac が不採用にしたときは、原則として JavaParser の解決と、失敗したときのバイトコード救済および除外の分類に進む。欠落か ERROR がある文は文の全体で不採用とし、生成した member の bytecode の救済と external の分類は残す。
  - 例外として、生成されるメンバーを知れないために呼び出し先が分からない呼び出しは、JavaParser の解決とバイトコード救済の両方に渡さず、`JAVA_UNRESOLVED_SYMBOL` の診断に残す。
    - 診断の metadata の `resolutionPhase` は `generated-member-guard` にする。止める単位は呼び出しで、同じ文のほかの呼び出しは後段に進む。
    - 後段の解決は生成されるメンバーを知らず、javac の索引が不採用にしても同じ誤った線を出し直すため。
    - 呼び出し先の解決とバイトコード救済を止めても、呼び出しが `publishEvent` のときは、イベントを受け取るメソッドへの線は出る。
    - ほかの不採用の条件には広げず、後段を止める対象は次に限る。
      - 内側のクラスかその supertype に `.class` が無いために、外側のクラスの無修飾の field が生成される field に隠され得る呼び出しと method reference
      - ローカルクラスとその member の型の `.class` にだけある生成 field に隠される field を使う呼び出しと method reference
      - 宣言元より上の superclass と interface のどれかに `.class` が無いために、選んだメソッドより適した overload が生成され得るメソッドの呼び出しと method reference。および、その呼び出しの戻り値を受け手にする呼び出しと method reference
  - javac の結果を使う処理の中で出た例外は捕まえず、解析の失敗にする。
- **見える範囲と依存をたどった範囲**: 見えない project がある context では、javac の呼び出し先索引を見える範囲と依存をたどった範囲の 2 つ作り、見える範囲の結果を優先する。
  - 依存をたどった範囲の結果が見えない project の型を指すときは捨てる。
  - 依存をたどった範囲の索引だけが解決した呼び出しは、依存をたどった範囲の JavaParser で解決し直した結果を捨てる条件に当たるとき、javac の結果を使わず JavaParser の解決に回す。
    - 対象は、受け手の型の違い、候補の絞り込みが変わる引数の違い、見えない project の型かその値を読む呼び出し、および method reference の扱いとする。
  - 2 回の javac と見える範囲の JavaParser のどれも解決できない呼び出しは、javac の索引を使える context に限り、依存をたどった範囲の JavaParser で解決し直す。
  - 解決し直した結果が次のどれかに当たるときは使わず、解決できない呼び出しの診断にする。
    - 見えない project の型を指す。
    - 受け手の型が 2 つの範囲で違う。ただし候補が 1 つのときは、選んだ method の宣言元が見える範囲の受け手の型か親にあれば使う。
    - 候補が 2 つ以上あり、型が 2 つの範囲で違う引数について、2 つの型を渡せるかどうかが全ての候補で同じだと確認できない。
    - 候補が 2 つ以上あり、受け手か引数の式が見えない project の型かその値を読み、受け手と引数の型が 2 つの範囲で一致すると確認できない。型が違っても候補の絞り込みが同じ引数は、一致と同じに扱う。
  - method reference は、`java.lang.Object` の method への参照を scope の外として扱う。名前の合う method の組が 2 つの範囲で違うときと、組が同じで overload があり参照の対象の型が変わり得るときは捨てる。
  - `publishEvent` の受け手と引数の式の型を見える範囲で求められないときは、依存をたどった範囲の同じ式で求める。2 つの範囲で型が食い違う式は使わず、引数の型が決まらないときは `JAVA_EVENT_UNRESOLVED` の診断を出す。
  - 理由と詳しい扱いは、[解析エンジンの Design Doc の「見える範囲と依存をたどった範囲」](../analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/DesignDoc.md#見える範囲と依存をたどった範囲) にある。
- **外部 API の隔離**: `com.sun.source..`、`javax.tools..`、`javax.lang.model..` の利用を新規の package `analysis/javac` に閉じ込める。
  - `ArchitectureTest`（ArchUnit）で隔離を機械的にチェックする。
- **対象コード非実行の境界**: javac は常に `-proc:none` と空ディレクトリの `-processorpath` で起動し、annotation processor と javac plugin を実行しない。
  - `ForwardingJavaFileManager` の `getClassLoader` でも対象 classpath のクラスローダーを返さず、生成 member スタブ化時の parse でも同じ制約を適用する。
  - 言語レベルは解析 context の設定から `--release` 相当へ写像する。
- **生成 member のメモリ内スタブ補完**: ソースに無い生成 member は、自 context とその索引が使う範囲（見える範囲か依存をたどった範囲）の依存 context の `classesOutputs` から読む。
  - `.class` から宣言を組み立て、メモリ上の `JavaFileObject` に差し込んで javac に渡す。
  - interface、annotation 型、ローカルクラスとその member の型には、スタブを差し込まない。
  - スタブを差し込まない型の `.class` にだけあるメソッドは、同じ名前の宣言がソースに無くても記録し、記録に当たる呼び出しを javac 索引で不採用にする。constructor は、ローカルの型（ローカルクラス、ローカルの record と enum、それらの member の型）のうち明示の constructor を持つ型を記録の対象にする。
    - `.class` の constructor の数がソースの側の constructor の数より多い場合に記録し、その型の constructor の呼び出しを引数の数によらず javac の索引で不採用にする。
    - `.class` の側は synthetic の constructor を数えない。ソースの側は javac がソースから作る constructor（record の canonical constructor など）も数える。
    - 引数の数ではなく constructor の数を比べるのは、ローカルクラスの constructor が捕捉した値の引数を `.class` に持ち、引数の数がソースとずれるため。
    - 明示の constructor を持たない型には、この記録をしない。
  - ローカルクラスとその member の型（スタブを差し込まない型）の `.class` にだけあり、ソースに宣言が無い field を記録する。synthetic の field は除き、interface は対象にしない。
    - 記録には、名前に加えて型と private かどうかを持つ。
    - 記録した field に隠される field（継承した field、外側のクラスの field）を使う文は、文の全体で javac の結果を使わない。
    - その隠される field を使う呼び出しと method reference は、後段の JavaParser の解決とバイトコード救済に渡さず診断に残す。診断の `resolutionPhase` は同じ `generated-member-guard` にする。
      - 後段の解決は生成される field を知らないため、javac の索引が不採用にしても、隠された field の型への同じ誤った線を出し直す。
    - `.class` にだけある生成 field の型と、隠される field の型が同じと言い切れるときは、後段を止めず javac の結果を使う。型が同じなら、隠される field を使ったとしても呼び出し先は同じになるため。
      - 同じと言い切れるのは、primitive、generic でないクラスと interface の型、それらの配列で、型が一致するときに限る。
      - どちらかの型が generic のとき（生成 field に `Signature` 属性がある、型引数を持つ、型変数である、raw 型である）は、型が同じに見えても javac の結果を使わず後段を止める。
    - 親クラスの private の生成 field は継承されないため、子クラスの型から親をたどるときは次の規則で扱う。
      - 使う型から親をたどって親クラスの private の生成 field に当たった道は、そこで打ち切り、その親より上は調べない。
      - 打ち切った後に別の道（interface）で使う field を宣言した型に着けば、隠さないとみなし、後段を止めない。
        - 例は、interface `J` が `log` を宣言し、`class L implements J` に private の `log` が生成され、`class M extends L implements J` が `log` を使う形。この形では `J.log` への線が出る。
      - 別の道で宣言元に着かず、使う型が宣言元の子である場合は、後段を止める。private の field が宣言元の field の継承を遮るため。
        - 例は、`B` が `log` を宣言し、`class L extends B` に private の `log` が生成され、`class M extends L` が `log` を使う形。
      - 使う型が宣言元の子でなく、生成 field も見つからなければ、囲むクラスを引き続き調べる。
      - その field を持つクラス自身と、そのクラスを囲むクラスとしてたどるときは数える。例は、そのクラスの内側の匿名クラスからの使用。
    - 対象にする書き方は、`log`、`this.log`、`L.this.log`、`new L().log` のような受け手の型を通す参照、そのローカルクラスを継承する型や、内側の匿名クラスからの使用。
      - 受け手のたどり方（配列の要素、条件式、switch 式、代入、`var` の変数、内側のクラスの生成）は、内側のクラスに `.class` が無い場合の無修飾の field の対象と同じにする。
    - 対象にしない形は、`super.log` と `((B) this).log` のように親の型を指定する形と、使う型がソースで同じ名前の field を宣言している形。どちらも線が出る。
    - `.class` が無いローカルクラスには、この記録が無い。
      - そのクラスで使う継承した field は、後段を止めない。
      - 外側のクラスの field は、「内側のクラスかその supertype に `.class` が無いために、外側のクラスの無修飾の field が生成される field に隠され得る」という規則で止まる。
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
  - 元ソースの行・列とスタブ境界を保ち、外部 jar からはスタブを注入しない。
- **不採用の単位**: 欠落か ERROR がある文は、文の全体で javac の結果を使わない。型の推論は 1 つの文の中で式から式へ伝わるためである。
  - 文の単位は、メソッドと初期化子の block の直下の文と、型の直下の field と enum の定数である。`if` や `while` の本体、block の lambda、匿名クラスの中身は、外側の文に含む。
  - 欠落か ERROR は、ERROR の範囲、欠けた型と継承元、不採用にした呼び出し、信用しない変数の使用、書けない field である。
  - 不採用の文で型を推論した変数（`var`、型を省いた lambda の引数、パターンの変数）は、後の文でも信用しない。
  - checked 例外の未処理は根拠から外す。抽象メソッドの未実装は、該当クラスと下位型上の未実装抽象メソッド名と同じ呼び出しを不採用にする。
  - 継承元が欠けたクラスは、クラスの全体を不採用にせず、欠落に当たった文だけを不採用にする。
    - 継承元が欠けたクラス自身が宣言した field と static の入れ子の型は不採用にしない。
      - 自身が宣言した field は欠けた継承元の同じ名前の field を隠し、自身が宣言した入れ子の型は欠けた継承元の同じ名前の型を隠すため。型と field の組み合わせでは成り立たず、自身の入れ子の型は欠けた継承元の同じ名前の field を隠さない。
- **`.class` が無いソースの型**: `.class` が無い型は、annotation で生成されるはずのメンバーが分からないため、選んだメンバーより適したものがあるかを判定できない。ソースのある型だけを対象にし、外部 jar と JDK の型は対象外にする。
  - 継承したメソッドか field を選んだとき、受け手の型と、その supertype（class と interface）のうち宣言元の supertype でない型のどれかに `.class` が無い場合は採用しない。受け手が型変数か交差型のときは全ての上限の型を対象にし、生成した入れ子の型が途中にあってもその先の型を調べる。
    - 無修飾の static メソッドの呼び出しと無修飾の field を static import で選んだときは、名前が合う static import（`*` を含む）の型のうち宣言元の下位型にも、この規則を使う。
  - 無修飾の呼び出しで、選んだクラスより内側の囲んでいるクラスか、その supertype に `.class` が無い場合は採用しない。static import で選んだときは、全ての囲んでいるクラスを調べる。
  - 外側のクラスの無修飾の field を使う式で、使用位置との間の内側のクラスかその supertype に `.class` が無い場合は採用せず、文の単位で不採用にする。
    - ソースのある型を対象にし、外側のクラスと field を宣言した型の両方に `.class` があるときだけこの規則を使う。コンパイルしていないプロジェクトで線が減らないようにするため。
    - `import static` した field はこの規則の対象外とする。
    - この field の規則では、内側のクラスの supertype にプロジェクトの出力の `.class` が無くても、依存の jar に `.class` があれば「`.class` がある」と数え、隠され得ると判定しない。数えるのは jar のファイルだけで、jar の `.class` の中の field は調べない。
    - 内側のクラス自身の `.class` は、プロジェクトの出力で判定する。継承したメンバー、無修飾の呼び出し、constructor の規則もプロジェクトの出力で判定する。
    - この field が生成される field に隠され得るとき、次の呼び出しと method reference は後段の JavaParser の解決とバイトコード救済に渡さず診断に残す。止める単位は呼び出しで、同じ文のほかの呼び出しは後段に進む。ただし、呼び出しが `publishEvent` のときは、イベントを受け取るメソッドへの線は出る。
      - その field を受け手にする呼び出しと method reference、およびその結果を受け手にする連鎖の呼び出し
      - その field で型が決まった `var` の変数と、拡張 for の `var` の変数を受け手にする呼び出しと method reference。例は `var x = log; x.go("x")` と `for (var l : logs) l.go("x")` で、try-with-resources の `var` も含む。二段以上も含む（`var x = log; var y = x; y.go("x")`、`var z = x.child; z.go("x")`、`var xs = logs; for (var l : xs) l.go("x")`）。
      - その field を外側のインスタンスにする内側のクラスの生成（`log.new Q()`）と、その結果を使う呼び出し
      - その field が値になる switch 式（`->` の値と `yield` の値）と、代入の左辺がその field の式（`(log = null).go("x")`）を受け手にする呼び出しと method reference
  - 宣言元より上の superclass と interface のどれかに `.class` が無いメソッドの呼び出しと method reference は採用せず、文の全体で javac の結果を使わない。
    - 選んだメソッドより適した overload が上の型に生成され得るため、後段の JavaParser の解決とバイトコード救済に渡さず診断に残す。診断の `resolutionPhase` は同じ `generated-member-guard` にする。
    - この規則で止める呼び出しの戻り値を受け手にする呼び出しと method reference も、後段を止めて診断に残す。
      - 例は `a.make("x").go("y")`、`var r = a.make("x"); r.go("y")`、`a.make("x")::go`。
      - 受け手のたどり方は、生成される field に隠され得る field の場合と同じにする。field の参照や `var` の変数などをたどり、引数はたどらない。
      - 対象外にした呼び出しの戻り値を受け手にする呼び出しと method reference は、後段を止めない。
    - 上の型の `.class` が依存の jar にあるときは、`.class` があるとみなす。
    - 次は対象にしない。
      - 宣言元の型自身に `.class` が無いとき。匿名クラスは、外側の名前のある型で判定する。コンパイルしていないプロジェクトで、引数のある呼び出しがすべて解決できなくなるため。
      - 仮引数の無いメソッド。上の型に同じ形が生成されても override するため、選ぶ先は変わらない。可変長引数のメソッドは仮引数があるので、引数を渡さない呼び出しを含めて対象にする。
      - field の参照。宣言元の field が上の型の field を隠すため。
      - 書かれた型名の型（`import static` では対象にする import の型）とその superclass のすべてに `.class` があるときの、次の static の呼び出しと method reference。依存の jar にあるときはあると数え、interface の static メソッドは継承されないため、上の interface の `.class` だけが欠けるときは線が出る。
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
  - 明示の constructor を持つクラスに `.class` が無い constructor の呼び出しは採用しない。`this(...)`、`super(...)`、匿名クラスの親の constructor、constructor の method reference を含む。
  - 匿名クラスと enum の定数の本体は、自分の `.class` の有無を確認しない。親の型を確認する。
  - field を使う式が当たったときは、呼び出しと同じく、文の全体を不採用にする。
- **スタブにできないメンバーの記録を調べる範囲**: 受け手が型変数か交差型のときは、全ての上限の型を調べる。囲んでいるクラスのメンバーでない無修飾の static メソッドは、名前が合う static import（`*` を含む）の型の記録も調べる。static import した field を使う式は、import した型の書けない field も調べる。
- **宣言位置による結び付けと帰属規則**: 呼び出し先が実ソースにあるときは宣言位置で `SourceMethodIndex` と結び付け、`methodId` は `BinaryNames` の規則を維持する。
  - enum の定数の本体から、本体に宣言が無い member を呼ぶときの帰属型は enum にする。
  - 内側のクラスや匿名クラスから、外側のクラスが scope の外の型から継承した method を呼ぶときの帰属型は、javac に合わせて外側のクラスにする。
  - 外部の型を継承する匿名クラスの constructor は親型の constructor を `AttributionResolver` へ通し、線を出さない規則を維持する。
- **フォールバックと観測性**: javac の索引を構築できない環境（JRE、非対応の言語レベル、構築時の実行例外）では fatal にしない。
  - `JAVA_JAVAC_UNAVAILABLE` warning（`omission` なし）を出して JavaParser の解決と救済で継続する。
  - 見える範囲の索引だけが使えない context は、依存をたどった範囲の結果から見えない project の型を指すものを捨てて使い、context ごとに `JAVA_JAVAC_UNAVAILABLE` の warning を 1 件出す。
  - この warning の message は、compile classpath に狭めた索引だけが使えないこと、理由、context id を含み、解析は失敗にならない。この context は stderr の要約行の `javacUnavailableContexts` に数えない。
  - `OutOfMemoryError` が実行時の例外に包まれて返った場合は、ラップを外して再送出し Core の heap 不足案内へ届ける。
  - 位置が一致しない call site は JavaParser の解決と救済へフォールバックし、stderr の `callSites=` 行に不一致件数（利用不可時は `unavailable`）を出力する。
- **SootUp の範囲**: SootUp は型階層と実装候補の索引のまま変えない。

## Considered Options

| 選択肢                                                             | 強み                                                                                           | 弱み                                                                                                                           |
| ------------------------------------------------------------------ | ---------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------ |
| **採用:** JavaParser を残し、呼び出し先は javac の索引を先に引く   | 依存 jar が増えない。Spring 解析と完全性 gate を維持しながら、コンパイラの解決に一致させられる | ソースを 2 回読む。JRE では javac が使えないためフォールバックが要る。javac が誤って採用すると JavaParser の結果より優先される |
| JavaParser を先に使い、解決できない呼び出しだけ javac の索引で補う | javac が誤って採用しても、JavaParser で解決できる呼び出しに影響しない                          | JavaParser が overload の選択を誤る場合や、enum の定数の本体で enum の側の宣言に結び付ける場合を直せない                       |
| JavaParser の救済層を書き方ごとに広げ続ける                        | 構成を変えずに済む                                                                             | 構文や型推論の組み合わせごとに規則が増え続け、保守コストが高い                                                                 |
| javac の不採用を式の形ごとに伝える                                 | 不採用にする呼び出しが少ない                                                                   | 推論が伝わる形を列挙しきれず、誤った線が残る                                                                                   |
| Eclipse JDT Core を追加する                                        | 解決精度は javac と同等                                                                        | 同梱する jar が大幅に増え、実行中 JDK とは別の release 向け API 切り替えに手間がかかる                                         |
| 解析全体を javac へ全面的に置き換える                              | ソースの読み取りが 1 回で済む                                                                  | Spring 解析・呼び出し台帳・帰属規則の大規模な書き直しになり、後退リスクが大きい                                                |
| バイトコード解析を主にする                                         | コンパイル済みの呼び出し先が正確                                                               | コンパイル済みの `.class` が必須になり、同一行の複数呼び出しを列まで区別できない                                               |
| 依存をたどった範囲の索引 1 つのままにする                          | javac の実行が context あたり 1 回で済む                                                       | 見えない型への誤った線が診断なしで出る                                                                                         |
| 見える範囲の索引 1 つだけにする                                    | javac の実行が context あたり 1 回で済む                                                       | 依存の signature（戻り値や引数の型）に見えない型がある呼び出しの線が欠ける                                                     |

## Consequences

### Positive

- 外部の依存を増やさずに、overload の選択、enum の定数の本体、生成 member の overload を含む呼び出し先をコンパイラの解決に合わせて特定できる。
- `analysis/javac` へ隔離して軽量な索引だけを残すため、Spring 解析・SootUp 候補統合・Protocol 契約を変えずに併用できる。
- javac が使えない環境でも warning を出して JavaParser の解決と救済で継続できる。

### Negative

- javac が誤って採用した呼び出しは、JavaParser の結果より優先される。
- 解析 context ごとに javac を実行するため、解析時間と一時的なメモリ使用量が増える。
  - 索引の構築直後に `JavacTask` と構文木を解放してピークメモリを抑える。
- 見えない project がある context では javac を 2 回実行するため、解析の時間が増える。
- JavaParser と javac の 2 つの構文木の間で呼び出し位置の正規化を揃え続ける必要がある。
  - 位置の不一致件数を `callSites=` 行に記録して回帰を検知する。
- 欠落か ERROR がある文では、javac が正しく解決できた呼び出しも JavaParser の解決と救済へ進み、解決できなければ診断が増える。
  - 生成される field に隠され得る外側のクラスの無修飾の field や、ローカルクラスに生成される field に隠される field を使う文も、文の全体で javac の結果を使わない。宣言元より上の superclass と interface のどれかに `.class` が無いメソッドの呼び出しと method reference を含む文も、同じく文の全体で javac の結果を使わない。条件式の中の lambda のように JavaParser が解決できない書き方では、同じ文の正しい線も消えて診断になる。
  - 匿名クラスの本体が 1 つの文に入る形では、本体の中の呼び出しが原因でも、外側の正しい線が診断になる。
- `.class` が無いソースの型を通る継承メンバーと、`.class` が無く明示の constructor を持つ型の constructor は、javac で解決しない。コンパイルしていないプロジェクトでは、JavaParser が解決できないこれらの呼び出しが診断に残り、strict の終了コードは 1 になる。
- 後段を止めて診断に残す呼び出しは、strict モードでは診断が 1 件でも残ると解析が失敗してグラフを出さないため、失敗する解析が増える。
  - `.class` がそろっていても、ローカルクラスに生成される field が後段を止める対象に当たると診断になり、strict モードでは解析が失敗してグラフを出さない。
  - 宣言元より上の型の `.class` だけが無い、一部だけビルドしたプロジェクトでは、生成されるメソッドが実際には無くても、正しい線が診断になる。strict モードでは解析が失敗してグラフを出さないため、失敗する解析が増える。
    - 上の型が interface だけの場合は、instance メソッドの呼び出しと、式を通すか無修飾の static の呼び出しが当たる。書かれた型名の型（`import static` では対象にする import の型）かその superclass に `.class` が無い場合は、static メソッドの呼び出しと method reference も当たる。
    - interface `I` を実装する `record R(int x) implements I` の `r.equals("x")` は、`I` の `.class` が無いと診断になる。`I` に `equals(String)` が生成されると選ぶ先が変わるため。
  - `B` が `log` を宣言し、`class L extends B` に private の field `log` が生成され、外側のクラスにも同じ型の `log` がある形では、正しい線が診断になる。
    - `class M extends L` が `log` を使うと、呼び出し先は外側の `log` の型のメソッドだが、`.class` がそろっていても後段を止めて診断に残す。
- 後段を止めない不採用の呼び出し（文の単位の不採用と、ほかの `.class` が無いソースの型の不採用）は、JavaParser かバイトコード救済が解決すると線が出る。lambda の中でない単純な呼び出しなどでは、生成される overload が分からなくても、継承元のメソッドへの線を出す。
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
- javac が通らない入力では、範囲を狭めないときは線が出る呼び出しが、解決できない呼び出しの診断になり、strict の実行が失敗することがある。
- lambda の引数の型に、見えない project の型と同じ単純名の型を書く呼び出しは、javac が通る入力でも、解決できない呼び出しの診断になることがある。
- 見えない型と同じ単純名の型が受け手か引数の型の親にあり、引数に見えない型を含む overload の戻り値の型が違うと、javac が通る `k(h.g(this, null))` と `T v = h.g(this, null)` が失敗する。
  - `allowIncompleteAnalysis` を指定しない実行で失敗する。
- 引数の型を間違えて別の overload を指し得る呼び出しと method reference は、線を出さず診断にする。
  - そのため、`allowIncompleteAnalysis` を指定しない実行が失敗する。
- 見えない型が絡む呼び出しでどの宣言が選ばれるかを確認できない書き方では、正しい線が消えて解決できない呼び出しの診断になり、`allowIncompleteAnalysis` を指定しない実行が失敗する。
  - 渡す値か呼び出す相手の型かその親と同じ単純名の見えない型があり、呼び出し先の引数に見えない型が含まれて見える範囲だけでは解決できないときに起きる。
  - 依存の project がビルド済みでも起きるが、一部の形はビルドしていないときだけ起きる。
  - 同じ条件のよく似た書き方では、範囲を狭めない解析が違う method への線を診断なしで出す。どの宣言が選ばれるかを確認できないときは、解決できない呼び出しの診断で知らせる。
  - 当たる書き方と例は、[解析エンジンの Design Doc の「正しい線が失われる書き方」](../analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/analysis/DesignDoc.md#正しい線が失われる書き方) にある。
- 呼び出しを捨てても、依存の project がビルド済みのときは診断が出ない形がある。
  - 例は `h.pick(null).o(this)`。
- `java.lang.Object` の method を override した method への method reference は、override への線を出さない。
  - 例は `p::toString`。
- 見える範囲の javac の索引だけが使えない context では、誤った線が残ることがある。
- 依存の project の型の親が、その project から見えない同じ名前の型と間違えられ、診断なしで listener へ線が出ることがある。
  - 関連する issue は [#214](https://github.com/Fukuemon/depwalk/issues/214)。
