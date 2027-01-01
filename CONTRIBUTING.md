# 開発の準備

必要なものは mise と、OS の `python3` である。Go、Java、Node.js、pnpm、apm のバージョンは `mise.toml` にある。`python3` は保護するブランチのフックが使い、`mise.toml` では入れない。

```sh
mise install
pnpm install
```

ルートの `package.json` は、文書のチェックとコミットのメッセージのチェックのツールだけを持つ。`pnpm install` は、`prepare` で lefthook の Git のフックを入れる。

スキルとフックは apm で配置し、Git で追跡しない。  
clone した後の最初のセッションで、セッションの開始のフックが配置する。手で配置するときは次を実行する。

```sh
apm install --frozen
```

`apm install` の後に配置先を `.gitignore` に足す post-install は、マシンごとに 1 度信頼させる。

```sh
apm lifecycle trust
```

## 文書を直すとき

文章の規則は textlint で、経緯の混入とリンクは docs のスクリプトで確認する。指摘された語は言い換え、`--fix` は使わない。

```sh
pnpm exec textlint <直した Markdown>
node .claude/hooks/docs/hooks/check-history.mts
node .claude/hooks/docs/hooks/check-links.mts
```

ローカル環境では直した文書に掛ける。CI の textlint が見る範囲と、その理由は [context/conventions.md の Check Exclusions](context/conventions.md#check-exclusions) にある。

`prh.yml` か `.textlintrc.json` を変えたときは、全文書に掛ける。

```sh
git ls-files -z '*.md' | xargs -0 pnpm exec textlint
```

`verified_commit` の後に実装が変わった文書は、`node .claude/hooks/docs/hooks/list-drift.mts` で一覧する。実装と読み比べてから `verified_commit` を進める。

## コミットするとき

コミットと push の前に、lefthook が次を確認する。設定は `lefthook.yml` にある。

- 保護するブランチへの直接のコミットと push を止める。
- ステージしたファイルを prettier で整形し、Markdown に textlint を掛ける。
- Go のコードや依存のルールを変えたときは、golangci-lint のチェック（depguard の依存の向きと、revive の export した識別子の doc）と、依存図の生成し直しを行う。
- commit-msg のフックで、commitlint がメッセージの形式を確認する。規則は `commitlint.config.mjs` にある。
- `feature/<issue 番号>` のブランチでは、commit-msg のフックが、要約に `#<issue 番号>` がなければ末尾に足す。ほかのブランチでは足さない。

- 変更の分け方とメッセージの書き方は、スキル write-commit に従う。

## ブランチとリリース

ブランチは、`main`、`develop`、issue ごとの作業用のブランチにする。

- `main` はリリース済みの状態を指す。v1 をリリースするまでは、初期のコミットのまま置く。`develop` は次のリリースに向けて変更を集め、デフォルトのブランチである。
- 作業用のブランチは `develop` から切る。名前は `feature/<issue 番号>` にし、不具合は `fix/<issue 番号>`、文書だけの変更は `docs/<issue 番号>`、それ以外の保守は `chore/<issue 番号>` にする。spec を消す pull request のために `spec-closeout.yml` が作るブランチだけは、`chore/closeout-<issue 番号>` になる。`develop` へは、pull request を通してマージする。
- リリースは、`develop` を `main` へ pull request でマージし、`main` のコミットにタグを付ける。バージョンはセマンティック バージョニングに従う。
- リリース後の緊急の修正は、`main` から `hotfix/<issue 番号>` を切り、`main` と `develop` の両方へマージする。
- 保護するブランチは `main`、`develop` である。直接はコミットせず、pull request を通してマージする。直接コミットを許す場面があれば、この行の下に場面と理由を書く。

<!-- 次のバージョンを何から決めるか。コミットメッセージからなら release-please、変更ごとの記述からなら changesets -->

```mermaid
gitGraph
    commit id: "v1.0.0" tag: "v1.0.0"
    branch develop
    checkout develop
    commit id: "dev-1"
    branch "feature/12"
    checkout "feature/12"
    commit id: "12-1"
    checkout develop
    branch "fix/13"
    checkout "fix/13"
    commit id: "13-1"
    checkout develop
    merge "fix/13" id: "PR #13"
    checkout "feature/12"
    commit id: "12-2"
    checkout develop
    merge "feature/12" id: "PR #12"
    checkout main
    merge develop id: "release" tag: "v1.1.0"
```

## issue と pull request

issue と pull request は GitHub で扱い、`gh` で操作する。

- 作業は issue から始める。pull request は 1 つの issue に対応させる。
- 題と本文の書き方は、スキル write-issue-pr に従う。

ラベルは `<軸>:<値>` の形にし、軸ごとに色をそろえる。

| 軸          | 値                                                                                                                                                  | 色        | 付け方                                                                           |
| ----------- | --------------------------------------------------------------------------------------------------------------------------------------------------- | --------- | -------------------------------------------------------------------------------- |
| `type:*`    | `type:requirements`、`type:feature`、`type:bug`、`type:research`、`type:design`、`type:impl`、`type:verify`、`type:docs`、`type:task`、`type:chore` | `#1d76db` | すべての issue に 1 件                                                           |
| `phase:*`   | `phase:design`、`phase:implementation`                                                                                                              | `#5319e7` | 設計の issue は `phase:design`、実装の issue は `phase:implementation`           |
| `domain:*`  | `domain:core`、`domain:traversal`、`domain:output`、`domain:analyzer-protocol`、`domain:java-analyzer`                                              | `#0e8a16` | 実装の対象が決まる issue に 1 件以上。横断は `domain:core`                       |
| `epic`      | `epic`                                                                                                                                              | `#fbca04` | 複数の段階や spec にまたがる親の issue                                           |
| `status:*`  | `status:designing`、`status:ready-to-implement`、`status:implementing`                                                                              | `#0052cc` | 設計の対象の issue に常に 1 件                                                   |
| `quality:*` | `quality:requirement-gap`、`quality:design-gap`                                                                                                     | `#d93f0b` | 前の段階の取りこぼしから派生した issue にだけ付ける。変更元の issue には付けない |

`.github/ISSUE_TEMPLATE/` のテンプレートは、種類ごとに次のラベルを付ける。

| テンプレート       | 種類         | ラベル              |
| ------------------ | ------------ | ------------------- |
| `requirements.yml` | 要求         | `type:requirements` |
| `bug.yml`          | 不具合       | `type:bug`          |
| `design.yml`       | 設計のタスク | `type:design`       |
| `impl.yml`         | 実装のタスク | `type:impl`         |
| `verify.yml`       | 検証のタスク | `type:verify`       |
| `docs.yml`         | 文書のタスク | `type:docs`         |

`type:task` を付けるテンプレートはない。新しいタスクには、設計、実装、検証、文書の 4 つのラベルのどれかを付ける。

`domain:*` の値は、モジュールに対応する。モジュールを増やすときは、ラベルも足す。
