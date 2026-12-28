# bytecode の member への救済は、型の根拠がある受け手にだけ行う

## Context

javac の結果を使えず JavaParser の解決にも失敗した呼び出しを、project の bytecode の member へ救済する場面がある。  
受け手の型が取れない呼び出しや、SAM の引数の数を推論できない method reference がある。  
宣言上の名前が一意であることだけを根拠に救済すると、別の overload や別型の同名 member に結び付き、誤った edge になる。  
また、JavaParser が解決できない呼び出しの連鎖の型を規則で推測して補うと、書き方ごとに規則が増え続け、誤った型付けの危険も増える。  
さらに、enum の定数の本体では、JavaParser が直接の `this` を enum 自身の型にし、定数の本体と enum の両方にある同じ名前の field を指す `this.r` も enum の field の型にする。  
その型を根拠に救済や external の除外を行うと、定数の本体の宣言への呼び出しや参照が enum の側に結び付くか、external として除外される。

## Decision

bytecode の member への救済は、classfile と確定した AST に型の根拠がある場合に限る。

- bytecode の member への救済は、型の根拠がある受け手にだけ行い、宣言上の名前が一意であることだけを根拠にする救済はしない。
  - 受け手の型が取れる場合（静的な型、暗黙の this での囲む型、method の呼び出しに限り囲む型の bytecode の field の型で補える単純名と `this.field`）にだけ救済を試みる。method reference では field の型で補わない。
- enum の定数の本体に直接ある修飾のない `this` を受け手にする method の呼び出し（`this.f()`）と method reference（`this::f`）は救済せず、未解決の diagnostic に残す。
  - JavaParser はこの `this` を enum 自身の型にするため、救済すると定数の本体の method への呼び出しや参照が enum の同じ名前の method に向く。
- enum の定数の本体と enum の両方に同じ名前の field があるとき、本体に直接ある `this.r.m()` と `this.r::m` は救済も external の除外もせず、未解決の diagnostic に残す。
  - 修飾のない `this` と括弧で囲んだ `this` を対象にし、定数の本体の中の匿名クラスやローカルクラスの `this` は対象外にする。
  - JavaParser はこの `this.r` を enum の field の型にするため、救済すると enum の field の型への線になるか、external として除外される。
  - 定数の本体にだけ field がある `this.r.m()` は、定数の本体の bytecode の field の型で補って救済でき、一意な member への線が出る。
- method reference の候補は SAM の引数の数で選び、関数型インタフェースの型の宣言から引数の数を推論できなければ救済せず diagnostic に残す。
- 型を推測する規則の層は持たない。呼び出しの連鎖の型は javac の索引と JavaParser の解決で決める。
  - ADR: [Java の呼び出し先の特定に javac の Compiler Tree API を追加し、JavaParser と併用する](adopt-javac-compiler-tree-api.md)

## Considered Options

| 選択肢                                                                    | 強み                                                                                         | 弱み                                                                                      |
| ------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------- |
| **採用:** 型の根拠がある受け手と SAM の引数の数が分かる候補だけを救済する | 継承した overload や別型の同名 member への誤った edge を防ぎ、型推測の規則を増やさずに保てる | javac の結果を使えない呼び出しで受け手の型や SAM の引数の数が取れないと diagnostic に残る |
| 名前による救済を広げる（型根拠なしで bytecode の member を特定する）      | 受け手の型や SAM の引数の数が分からなくても edge を増やせる                                  | 継承した overload を検証できず、誤った edge のリスクが高い                                |
| 型を推測する規則の層で呼び出しの連鎖の型を復元する                        | javac が使えない環境でも連鎖の型を補える                                                     | 構文や型推論の組み合わせごとに規則が増え続け、保守コストと誤った型付けのリスクが高い      |

## Consequences

### Positive

- 型の根拠がない救済による誤った edge を防げる。
- enum の定数の本体で JavaParser が enum の型として扱う `this` と同じ名前の field による、誤った edge と external の誤った除外を防げる。
- 連鎖の型の解決を javac の索引と JavaParser に任せられるため、型を推測する規則の保守が要らない。

### Negative

- javac が使えない環境や javac が不採用にした文で、受け手の型や SAM の引数の数を取れない呼び出しと、enum の定数の本体で救済を見送る `this` や同じ名前の field の呼び出しは diagnostic に残る。
