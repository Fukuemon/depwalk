---
type: context
title: 技術スタック
description: Go と Java のツールの役割とバージョンの所在、依存を足す条件、主なコマンド、Gradle、SootUp、JDK を上げるときの確認、Analyzer の作り始め。バージョンそのものと選んだ理由は書かない
status: stable
governs:
  - mise.toml
  - package.json
  - core/go.mod
  - scripts/golangci-lint.sh
  - analyzers/java/build.gradle.kts
  - analyzers/java/settings.gradle.kts
  - analyzers/java/model-provider/build.gradle.kts
  - analyzers/java/gradle/wrapper/gradle-wrapper.properties
  - .github/workflows/ci.yml
verified_commit: 5dad40d699e6c0eb1c9c50dc3de02dabaa2240b4
---

# 技術スタック

## Toolchain

ツールのバージョンは次のファイルにある。

- `mise.toml`: Go、Java（JDK）、Node.js、pnpm、uv、apm
- `core/go.mod`: Core の Go のバージョンと、モジュールと依存。CI の Go もこのバージョンを使う。
- `analyzers/java/build.gradle.kts`: Java Analyzer の依存のライブラリ、Shadow のプラグイン、Analyzer が動く JDK の toolchain
- `analyzers/java/model-provider/build.gradle.kts`: Gradle の custom model provider が compile に使う Gradle API と Java の release
- `analyzers/java/settings.gradle.kts`: Gradle の toolchain の JDK を取得する foojay のプラグイン
- `analyzers/java/gradle/wrapper/gradle-wrapper.properties`: Java Analyzer を build する Gradle
- `scripts/golangci-lint.sh`: golangci-lint
- `package.json`: 文書の整形とチェック、コミットのメッセージのチェック、Git のフックのツールと、`packageManager` の pnpm
- `.github/workflows/ci.yml`: CI の JDK（setup-java の `java-version`）。Java の job は `mise.toml` を読まないので、`mise.toml` と揃える。

Core の実装の基盤は ADR にある。  
ADR: [Core を Go と Go modules で実装し、依存を Cobra と標準ライブラリに絞る](../adr/core-implementation-foundation.md)

Core（`core/`）のツールの役割は次のとおり。

- Go: Core を実装する。
- Go modules: `core/go.mod` を module の manifest にする。
- Go の標準のコマンド: build、test、vet、fmt をタスクとして実行する。make のようなラッパーは置かない。置く条件は [conventions.md](conventions.md#shared-configuration) にある。
- `github.com/spf13/cobra`: CLI のコマンドと flag を組み立てる。
- `go vet`: Go の静的なチェックを行う。
- golangci-lint: depguard と、revive の exported のルールだけを有効にする。depguard は package の依存の向きを、revive は export した識別子の doc の有無を確認する。依存の規則は [codebase.md](codebase.md#dependency-rules) にある。
- `gofmt`: Go のコードを整形する。Go の標準の formatter を正とする。
- Go の標準の `testing`: unit テスト、contract テスト、E2E を実行する。E2E は `core/e2e` にある。

Java Analyzer（`analyzers/java/`）のツールの役割は次のとおり。

- Java: Java Analyzer を実装する。Kotlin は使わない。
  - ADR: [Java Analyzer を Java で実装し、Kotlin を採らない](../adr/java-analyzer-in-java.md)
- Gradle（Kotlin DSL）と `gradlew`: Java Analyzer を build し、テストする。
- Shadow のプラグイン: Java Analyzer を 1 つの fat jar にする。Core は `java -jar` の 1 つのコマンドで起動する。
- JavaParser: ソースを構文木にする。
- SymbolSolver: 型を解決し、javac の結果を使えないときに呼び出し先を解決する。
- `jdk.compiler`（javac の Compiler Tree API）: 呼び出し先を先に引く索引を作る。`java.lang.classfile` で compile 済み `.class` の生成 member を補う。
  - ADR: [Java の呼び出し先の特定に javac の Compiler Tree API を追加し、JavaParser と併用する](../adr/adopt-javac-compiler-tree-api.md)
- SootUp: 型の階層と、override と interface の実装の候補を引く。使う範囲は [Java Analyzer の Design Doc の「解析の 3 段」](../analyzers/java/DesignDoc.md#解析の-3-段) にある。
  - ADR: [Java Analyzer に SootUp による型階層の補完と Spring DI の解決を 1 つの feature として導入する](../adr/adopt-sootup-and-spring-di-resolution.md)
- Gradle Tooling API: source root を自動で discovery するときに、対象の build の model を取得する。
  - ADR: [source root を指定しない request では、Gradle Tooling API で build の実効 model から解析 context を discovery する](../adr/adopt-gradle-tooling-api-discovery.md)
- slf4j-nop: Tooling API が slf4j に出す log を捨て、Analyzer の stdout と stderr に Gradle の log を出さない。
- foojay のプラグイン: Gradle の toolchain の JDK を取得する。`gradleCompatibilityTest` が daemon の JVM に使う JDK も、これで取得する。
- Jackson（jackson-databind）: Protocol の JSONL の request を読み、record を書く。
- custom model provider（`analyzers/java/model-provider`）: Gradle の daemon の上で読み込まれ、build の model を返す。古い Gradle の daemon でも読み込めるよう、Java 8 の classfile にする。
- JUnit: Java Analyzer の unit テストを実行する。
- Lombok: テストの中で、Lombok が生成する member の解決を確認するために使う。
- ArchUnit: Java Analyzer の package が外部のライブラリを import してよい範囲をチェックする。

リポジトリのルートのツールの役割は次のとおり。

- mise: ランタイムとツールのバージョンを `mise.toml` で固定する。
- pnpm: ルートの `package.json` のツールを入れる。ルートの `package.json` は、文書の整形とチェック、コミットのメッセージのチェック、Git のフックのツールだけを持つ。
- lefthook: Git のフックからチェックを実行する。確認する内容は [CONTRIBUTING.md](../CONTRIBUTING.md#コミットするとき) にある。
- prettier、textlint、commitlint: Markdown と設定ファイルを整形し、文書とコミットのメッセージをチェックする。
- apm: agent-harness のスキルとフックを配置する。

依存を足すときは、次の条件に従う。

- Core は Go の標準のライブラリと内部の package を優先する。JSONL、外部のプロセスの実行、graph、Console と JSON の出力、テストは、標準のライブラリで書く。
- Core の実行時の依存は Cobra だけにする。設定ファイルと環境変数の binding が要件になるまで、`viper` を入れない。
- JSON の処理は `encoding/json/v2` と `encoding/json/jsontext` で書く。
  - `GOEXPERIMENT` の指定は要らない。`GOEXPERIMENT=nojsonv2` を指定した build は失敗する。
  - v2 のデフォルトは、map のキーの順を固定せず、`<`、`>`、`&`、U+2028、U+2029 をエスケープしない。CLI が出す JSON と Analyzer への要求では、`json.Deterministic`、`jsontext.EscapeForHTML`、`jsontext.EscapeForJS` を指定する。指定を落とすと、出力のバイト列が変わる。
  - JSONL の parser は、対になっていない surrogate のエスケープを受け付けるために、`jsontext.AllowInvalidUTF8` を指定する。この指定は不正なバイト列も通すので、`utf8.Valid` で先に拒否する。
- golangci-lint のバージョンは、`scripts/golangci-lint.sh` の中で `go run <pkg>@<version>` の形で固定する。`go.mod` の tool directive にしない。
  - tool directive にすると、linter の依存が Core の `go.mod` と `go.sum` に入る。
- `govulncheck` と、リリースを自動化する設定は入れていない。CI のチェックかリリースの手順が要件にした時点で入れる。
- テストのライブラリを足す条件は [testing.md](testing.md#mocking-and-test-data) にある。

主なコマンドは次のとおり。  
テストのコマンドは [testing.md](testing.md#test-types-and-guarantees) にある。

- `cd core && go build ./...`: Core を build する。実行ファイルは書き出さない。
- `cd core && go build -o ../dist/depwalk ./cmd/depwalk`: CLI の実行ファイルを `dist/depwalk` に作る。
- `cd core && go vet ./...`: Core に `go vet` を掛ける。
- `cd core && go fmt ./...`: Core を整形する。整形済みかは `cd core && test -z "$(gofmt -l .)"` で確認する。
- `cd core && go mod tidy`: Core の依存を整理する。
- `cd core && go get <module>@<version>`: Core に依存を足す。
- `scripts/golangci-lint.sh ./...`: Core の依存の向きと、export した識別子の doc の有無を確認する。
- `cd analyzers/java && ./gradlew shadowJar`: Java Analyzer の fat jar を `analyzers/java/build/libs/java-analyzer.jar` に作る。
- `pnpm exec lefthook run pre-commit`: コミットの前のチェックをまとめて実行する。lefthook は `package.json` の devDependencies で入る。

ローカル環境で Java のプロジェクトを解析するコマンドは次のとおり。  
リポジトリのルートで、上の `go build -o` で作った `dist/depwalk` を使う。  
flag の体系は [CLI の Design Doc](../core/internal/cli/DesignDoc.md) にある。

```sh
# source root を Gradle の build model から自動で discovery する
./dist/depwalk analyze <workspace-root> --language java --analyzer-cmd "java -jar analyzers/java/build/libs/java-analyzer.jar"

# source root を明示する。--source-root は繰り返せる。preview の機能は --analyzer-meta javaPreview=true で有効にする
./dist/depwalk analyze <workspace-root> --language java --source-root <relative-root> --analyzer-cmd "java -jar analyzers/java/build/libs/java-analyzer.jar" --analyzer-meta classpath= --analyzer-meta javaLanguageLevel=21

# 1 つのメソッドから caller を探索し、JSON で出す
./dist/depwalk analyze <workspace-root> --language java --analyzer-cmd "java -jar analyzers/java/build/libs/java-analyzer.jar" --method "com.example.UserService#findById(java.lang.Long)" --direction caller --format json
```

## Upgrade Checks

Gradle の対応範囲、Tooling API、custom model provider のバージョンを変えるときは、次を確認する。

- 対象の Gradle の範囲は、次を同時に直す。Gradle の discovery の ADR は直さない。
  - [discovery の Design Doc](../analyzers/java/src/main/java/com/fukuemon/depwalk/javaanalyzer/discovery/DesignDoc.md)
  - `GradleVersionSupport` の対象の範囲と、同梱する Gradle のバージョン（`BUNDLED_GRADLE_VERSION`）
  - `GradleCompatibilityMatrixTest` の `@CsvSource` の anchor（Gradle と daemon の JDK の組）
  - `GradleVersionSupportTest` の `@CsvSource`（対象の範囲の境界と、daemon の JVM との互換の判定表）
  - `analyzers/java/build.gradle.kts` の `gradleCompatibilityTest` の `matrixJdkMajors` と `description`
  - `analyzers/java/build.gradle.kts` の `gradle-tooling-api` のバージョン。`BUNDLED_GRADLE_VERSION` と同じ値にする。
- 現在の対象の範囲は、ADR ではなく Design Doc に書く。
- `cd analyzers/java && ./gradlew gradleCompatibilityTest` で、anchor ごとの Gradle と daemon の JVM の組み合わせを確認する。
  - 確認する観点は、provider が読み込めること、model のフィールド、task を実行しないこと、出力の隔離、固定した Graph である。
- provider が呼んでよい Gradle API は、対応範囲の下限の Gradle に存在し、上限までの Gradle で削除されていないものに限る。
  - provider は下限の Gradle API で compile するが、実行するのは対象の build の daemon である。compile が通っても、実行時に `NoSuchMethodError` になる。
  - 例: `ProjectDependency.getDependencyProject()` は Gradle 9.0 で削除され、代わりの `ProjectDependency.getPath()` は 8.11 で追加されたため 7.6 にない。project の依存は、両方の系列にある `ResolutionResult` の `ProjectComponentIdentifier#getProjectPath()` から集める。
  - provider に API の呼び出しを足すときは、下限と上限の両方の Gradle の Javadoc で存在を確認する。

SootUp か、Analyzer が動く JDK のバージョンを変えるときは、次を確認する。

- SootUp が読める classfile の major は、SootUp が依存する ASM のバージョンで決まる。ASM は SootUp の jar に含まれず、推移的な依存として fat jar に入る。Analyzer の JDK の classfile の major を、その ASM が読めるかを確認する。
  - 読めない major に当たると、`guardQuery` が `unavailable` を返す。bytecode による型の階層の補完と、bytecode にだけある member の救済が、例外を出さずに無効になる。
  - 失敗が diagnostic に出ないため、原因の分からない `JAVA_INCOMPLETE_ANALYSIS` や候補の edge の欠落を見たら、まず classes output の classfile のバージョンを確認する。
  - この回帰をテストで検出する設定は [testing.md](testing.md#mocking-and-test-data) にある。
- SootUp を上げるときは、型の階層の API の挙動を先に確認する。
  - 解析の結果の edge の数が変わるため、E2E の fixture で上げる前と後の edge の数を比べる。
- JDK を上げたときは、JVM が Analyzer の stderr に警告を出さないかを確認する。
  - JDK 24 以降の JVM は、Tooling API が native-platform を読み込むときに、stderr に警告を出す。
    - 警告の文は `WARNING: A restricted method in java.lang.System has been called` 系である。
  - fat jar の manifest に `Enable-Native-Access: ALL-UNNAMED` を設定して警告を抑えている。設定は `analyzers/java/build.gradle.kts` の `shadowJar` にある。
  - E2E の CLI 層の `TestGradleMultiProjectCLI` が、stderr が depwalk の固定の行だけであることを確認し、この回帰を検出する。
- JDK を上げたときは、`jdk.compiler` の `--release` 下限・`--enable-preview` の条件・`java.lang.classfile` API の互換も確認する。
  - `JavacCallIndexTest` で位置合わせ、生成 member スタブ注入、`-proc:none`、利用不可フォールバックが通ることを確認する。

## Scaffolding

- 新しい Analyzer は、Analyzer Protocol の SPI と JSONL のスキーマに合わせて作り始める。
  - Protocol、SPI、Model のスキーマは [Analyzer Protocol の Design Doc](../core/internal/protocol/DesignDoc.md) にある。
- 対象の言語の公式のツール（パーサーなど）があれば、それを使う。
- 作った後に、このリポジトリの命名と Protocol の契約に合わせる。
- Core の新しいコードは `core/` の中に作る。置き場の規則は [codebase.md](codebase.md#placement-rules) にある。
