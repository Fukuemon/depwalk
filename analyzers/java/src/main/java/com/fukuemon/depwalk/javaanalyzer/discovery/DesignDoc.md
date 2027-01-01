---
type: feature-design
title: "Java Analyzer: Source root discovery"
description: Gradle の build model から source root と classpath を得る方式、互換の範囲、安全の境界
status: stable
governs:
  - analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/discovery
  - analyzers/java/model-provider
verified_commit: d44c349300a64279c33deec4daf393184b19e42c
---

# Java Analyzer: Source root discovery

## Overview

discovery は、Java Analyzer が**解析の対象のソースと classpath をどう決めるか**を担う。  
利用者が `--source-root` を明示しない場合は、Gradle の build model へ問い合わせて、source root、compile classpath、classes output を得る。  
この方式は対象のプロジェクトの build logic を評価するため、network や credential provider に触れうる。  
その安全の境界も discovery が持つ。

Java Analyzer の全体と、この文書で使う語（classpath、classes directory、source root）は [Java Analyzer の Design Doc](../../../../../../../../DesignDoc.md) にある。  
ADR: [Gradle Tooling API による source root の自動 discovery を採用する](../../../../../../../../../../adr/adopt-gradle-tooling-api-discovery.md)

問い合わせには [Gradle Tooling API](https://docs.gradle.org/current/userguide/tooling_api.html) を使う。  
Gradle Tooling API は、外部のプログラムから Gradle に build を評価させ、project の階層、依存の関係、source のディレクトリを得る仕組みである。  
**build を評価する**ことが、安全の境界の話につながる。

## Scope

対象は次のとおり。

- 利用者が `--source-root` を書かなかったときに、解析の対象のソースを見つける方法
- 型の解決に要る classpath を得る場所
- Gradle を呼ぶことで生じる副作用（build logic の評価）の扱い
- 対応する Gradle と JVM のバージョンの範囲と、範囲の外のときの失敗の分類

対象外は次のとおり。

- 得た source root と classpath を使った型の解決。
  - [解析エンジンの文書](../analysis/DesignDoc.md) にある。
- request の metadata の key の一覧。
  - [Protocol への写像の文書](../protocol/DesignDoc.md#metadata-契約) にある。

## Design

### 方式の選び方と解析の context

`analysisRequest.sourceRoots` の有無で、方式を排他に選ぶ。

| 方式            | 入力                                                                                   | discovery と context                                                                                                            |
| --------------- | -------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| 明示の override | `sourceRoots` を 1 件以上と `classpath` と `javaLanguageLevel`、要るなら `javaPreview` | Gradle の runtime を完全に bypass し、全 root と global の classpath から単一の synthetic な `SourceSetAnalysisContext` を作る  |
| 自動 discovery  | `sourceRoots` を指定しない                                                             | Gradle Tooling API で build model を得て、各 Gradle の project の `main` の source set ごとに `SourceSetAnalysisContext` を作る |

自動 discovery は、filesystem の convention や root module の include の記述を独自に解析しない。  
Gradle Tooling API `9.7.1` と、一時の init script から注入する同梱の custom model provider を使う。  
provider は、project ごとに次の値を返す。

- project identifier
- project の directory
- `main` の source roots
- compile classpath
- classes output
- project dependencies
- 実効の source language level
- preview の有無

provider は、build の全体の値として、included build の root の directory も返す。  
project の directory と included build の root の directory は、workspace の外の project、または included build の除外の判定と warning に使う。  
使い方は「root の正規化と検証」の節にある。  
ADR: [source root を指定しない request では、Gradle Tooling API で build の実効 model から解析 context を discovery する](../../../../../../../../../../adr/adopt-gradle-tooling-api-discovery.md)

task の実行と source の生成は行わない。  
`test` と名前付きの source set は、明示の override で指定された場合を除いて、対象の外にする。  
一時の provider と init script は、workspace の外へ置く。

source language level は、compile の task の `release` を優先し、なければ実効の `sourceCompatibility` を使う。  
`targetCompatibility`、Analyzer の JVM、daemon の JVM、project の toolchain から parser の level を推測しない。

### Gradle と JVM の互換の範囲

Java と Gradle の version は、次の軸に分ける。  
**軸をまたいだ推測と代用を禁止する。**

1. Analyzer の runtime の JDK: JDK 25 に固定する。
2. Gradle の daemon の JVM: 対象の Gradle の互換の条件で選ぶ。
3. 対象の project の compile の toolchain: 対象の project の build の定義が決める。
4. parser に渡す source language level と preview: 決め方は「方式の選び方と解析の context」の節にある。

自動 discovery の version の matrix は次のとおり。

- 同梱の Tooling API の client と、Analyzer の build の wrapper: `9.7.1`
- 対象の Gradle: `7.6.5 <= version < 9.8.0`
- wrapper がない build: 同梱の `9.7.1` を使う。
- custom provider: Gradle `7.6.5` の API を baseline にし、Java の `--release 8`、classfile の major 52 にする。
  - compile に使う再配布の API の artifact（`dev.gradleplugins:gradle-api`）は、`7.6.4` が最後のため、`7.6.4` に対して compile する。
  - patch release は public API を変えないため、`7.6.5` より新しい API の参照を混ぜない契約は、より強く満たされる。
- Analyzer の client の JVM: JDK 25 に固定する。
- daemon の JVM: 対象の build の wrapper と Gradle の設定が選び、Gradle の公式の Java の互換の matrix に従う。
  - depwalk は、JDK の download、同梱、自動の選択のどれも行わず、Analyzer の JDK 25 を古い Gradle の daemon へ強制しない。

次の図は、request から Gradle の daemon までの流れと、各段のバージョンを示す。

```mermaid
flowchart TD
    req["analysisRequest"] -->|"sourceRoots を明示"| bypass["Gradle runtime を完全 bypass"]
    req -->|"sourceRoots 未指定"| tapi["bundled Tooling API client 9.7.1<br/>(client JVM: JDK 25 固定)"]
    tapi --> target["対象 Gradle 7.6.5 以上 9.8.0 未満<br/>(wrapper がなければ bundled 9.7.1)"]
    tapi -->|"一時 init script で注入"| provider["custom model provider<br/>Gradle 7.6.5 API / Java 8 classfile"]
    target --> daemon["daemon JVM<br/>対象 build が選ぶ"]
    provider -->|"daemon 上で load"| daemon
```

明示の `sourceRoots` の方式は、wrapper の判定、Tooling API、provider の load、daemon の matrix をすべて bypass する。

対応の範囲を変えるときの手順は [tech-stack.md の Upgrade Checks](../../../../../../../../../../context/tech-stack.md#upgrade-checks) にある。

### daemon の JVM の明示の指定

daemon の JVM は、対象の Gradle の互換の条件に従って選び、project の compile の toolchain や source language level とは別の軸で扱う。  
daemon の JVM が対象の Gradle の互換の範囲を外れることがある。例えば、Analyzer の JVM が daemon に引き継がれるときである。  
この場合は、request の `metadata.gradleJavaHome` で daemon の JVM を明示して指定できる。

- 値は要素 1 の path にし、CLI からは `--analyzer-meta gradleJavaHome=<path>` で渡す。
- 互換のある JDK を暗黙に自動で探さず、明示の override だけを受け付ける。
  - ADR: [source root を指定しない request では、Gradle Tooling API で build の実効 model から解析 context を discovery する](../../../../../../../../../../adr/adopt-gradle-tooling-api-discovery.md)
- 指定の path が要素 1 の実在する java home（`bin/java`、Windows では `bin/java.exe` が実行できる directory）でなければ、`JAVA_INVALID_REQUEST` で拒否する。
- 明示の `sourceRoots` の方式では解釈しない。

### root の正規化と検証

root は、`/` で区切る workspace からの相対 path へ正規化する。  
正規化と検証の規則は次のとおり。

- 明示の root、または workspace の中の project の source set として採った root か file の realpath が、workspace の外へ出る場合は fatal にする。
- project の directory の realpath が workspace の root の realpath の下にない project は、root の検証の前に scope から外す。
  - realpath を解決できない project も外す。
  - 外したことは、run あたり 1 件の `JAVA_SOURCE_ROOT_EXCLUDED` の warning へ件数をまとめて報告する。
  - ADR: [source root を指定しない request では、Gradle Tooling API で build の実効 model から解析 context を discovery する](../../../../../../../../../../adr/adopt-gradle-tooling-api-discovery.md)
- root build の project の階層に含まれない composite と included build は、workspace の中のものも含めて、v1 の model の対象の外である。
  - provider が報告する included build の root ごとに、`JAVA_SOURCE_ROOT_EXCLUDED` の warning を 1 件出し、`--source-root` での明示の override を案内する。
  - 知らせずに抜け落ちることを残さないためである。
- model が返す解決済みの artifact は、外部の依存として使える。
- directory の symlink は再帰で追わない。
- 完全な重複は先勝ちで除く。
  - 一方が他方を包含する root は、request の曖昧さとして拒否する。
- 明示の root の欠落、directory でないこと、読み取れないことは fatal にする。
  - 自動 discovery で存在しない root は、生成の前の source とみなして外す。
- 最終の source file は、絶対の realpath で重複を除く。
- `include` と `exclude` と全 location は、常に `workspaceRoot` の座標で評価し、module と root の ID は graph に持ち込まない。

各自動の context は、compile classpath の project の context と、自身の classpath だけを solver につなぐ。  
javac の索引を使えない context だけは、model の project dependency をたどって届く context まで solver につなぐ。  
2 つの範囲の違いは、[解析エンジンの Design Doc](../analysis/DesignDoc.md#見える範囲と依存をたどった範囲) にある。  
明示の方式は、synthetic な context の global の classpath を使う。  
location は source index から取り、solver の origin と、project dependency をたどった到達性が一致するときだけ、別の context の source へ対応付ける。

制約として、included build に root の build と同じ path の project があるとき、正しくビルドできるコードで、診断なしに誤った呼び出し先への線が出る。  
build model は依存を project の path だけで返すので、どの build の project かを区別できない。  
依存していない root の build の同じ path の project が、見える範囲に入る。  
直し方と直す時期は決まっていない。

### Gradle の runtime と安全の境界

自動 discovery は、対象の build logic を利用者の権限で評価し、その副作用を sandbox に閉じ込めない。  
この前提と、CLI の help と安全の通知が伝える内容は、[operations.md の Environments](../../../../../../../../../../context/operations.md#environments) にある。

自動 discovery を始める各 run では、build を評価する前に、Analyzer の stderr へ安全の通知の定型文を出す。  
定型文は、run をまたいで同じ文面にする。

discovery の開始と終了、使った Gradle の version、project と root と除外した source set の件数、discovery の所要時間も stderr へ出す。  
失敗の安定した category は、stderr ではなく error record の message と metadata に載せる。  
Gradle から来た自由な文は出力しない。

Gradle の stdout と stderr は、Protocol と CLI の出力へ渡さずに捨てる。  
Gradle の distribution を取得するときに Tooling API が JVM の標準出力と標準エラーへ直接書く進捗も、同様に捨てる。  
例外は、raw の message、URL の query、credential、絶対 path をそのまま返さず、分類した code と sanitize した message と detail に変える。  
非漏洩を保証する範囲は [operations.md の Secrets](../../../../../../../../../../context/operations.md#secrets) にある。

### discovery の失敗の reason

discovery の失敗は、どれも `JAVA_GRADLE_MODEL_ERROR` の fatal にし、次の安定した reason で区別する。  
error record の metadata は、`reason` と、失敗した段階の `phase` を持つ。

| `reason`                     | `phase`         | 出る場面                                                                                       |
| ---------------------------- | --------------- | ---------------------------------------------------------------------------------------------- |
| `connection-failed`          | `connect`       | 対象の build の environment を Tooling API で読めない                                          |
| `unsupported-gradle-version` | `version-check` | Gradle の version が範囲の外か、version を判定できない custom distribution                     |
| `daemon-jvm-incompatible`    | `version-check` | daemon の JVM の version が互換の範囲の外か、判定できない                                      |
| `provider-incompatible`      | `model-request` | 同梱の provider を一時の directory へ用意できないか、provider が不完全な model を返した        |
| `model-request-failed`       | `model-request` | model の取得の Tooling API の呼び出しが失敗した。daemon の上での provider の load の失敗を含む |
| `no-java-source-roots`       | `model-request` | model の全 project を通じて、main の Java source root が 1 件もない                            |

daemon の上での provider の load の失敗は、原因を特定できないため、`model-request-failed` として報告する。  
ADR: [source root を指定しない request では、Gradle Tooling API で build の実効 model から解析 context を discovery する](../../../../../../../../../../adr/adopt-gradle-tooling-api-discovery.md)

model が source root を返した後に、除外と検証を経て有効な root が 0 件になった場合は、`JAVA_NO_SOURCE_ROOTS` の fatal にする。

## Interface

### 読む値

- `analysisRequest.sourceRoots`: 指定があれば明示の override の方式を、なければ自動 discovery の方式を選ぶ。
- `analysisRequest.metadata` の `classpath`、`javaLanguageLevel`、`javaPreview`、`gradleJavaHome`: 方式ごとの必須と禁止は [Protocol への写像の文書](../protocol/DesignDoc.md#metadata-契約) にある。

### 出す値

- stderr: 安全の通知の定型文、discovery の開始と終了、Gradle の version、project と root と除外した source set の件数、discovery の所要時間
- `JAVA_GRADLE_MODEL_ERROR` の error record の metadata: `reason` と `phase`
- `JAVA_SOURCE_ROOT_EXCLUDED`（warning）と、`JAVA_INVALID_SOURCE_ROOTS`、`JAVA_NO_SOURCE_ROOTS`、`JAVA_GRADLE_MODEL_ERROR`（fatal）
  - 意味は [Protocol への写像の文書](../protocol/DesignDoc.md#diagnostic--error-code-体系) にある。

### チェック

- `cd analyzers/java && ./gradlew gradleCompatibilityTest`: 下の Verification の anchor を確認する。
  - `./gradlew test` は、tag `gradle-compat` のテストを除くため、この matrix を実行しない。

## Verification

Gradle と daemon の JVM の互換は、`analyzers/java/build.gradle.kts` の `gradleCompatibilityTest` の task が、次の anchor で確認する。

- Gradle `7.6.5` と daemon の JDK 8
  - この anchor は、`gradleJavaHome` の方式で daemon の JVM を固定し、override が `gradle.properties` と同じく働くことを確認する。
- Gradle `8.14.5` と daemon の JDK 17
- Gradle `9.7.1` と daemon の JDK 25

anchor ごとに、同じ fixture に対して次を確認する。

- provider を load できること
- model の field（project の数、source root、language level、project の依存）が一致すること
- task を実行しないこと
- 出力を隔離すること。
  - stderr は depwalk の固定の行だけである。

範囲の外の Gradle を実際の daemon で使ったときに、`unsupported-gradle-version` と明示の override の案内で失敗することも確認する。  
daemon の JDK を用意する方法と、解決できないときに失敗させる契約は [testing.md の Runtime Requirements](../../../../../../../../../../context/testing.md#runtime-requirements) にある。

## Open Questions

未解決の論点は次のとおり。

- [#210](https://github.com/Fukuemon/depwalk/issues/210): included build に root の build と同じ path の project があるときの誤った線。関連は [root の正規化と検証](#root-の正規化と検証)。
