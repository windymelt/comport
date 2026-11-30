# リリース手順

`v*`タグをpushすると、`.github/workflows/release.yml`が4ターゲットのバイナリをビルドし、GitHub Releaseを公開します。このリポジトリではimmutable releaseを有効にしています。公開したReleaseのタグと添付ファイルは変更できません。Releaseを削除しても、同じタグ名は使えません。リリースするときは、以下の手順を上から順に進めてください。

以下の例では、リリースするバージョンを`X.Y.Z`、前回のバージョンを`A.B.C`と書きます。

## 1. READMEのバージョン表記を更新する

READMEはビルド時にバイナリへ埋め込まれ、`--agent-instructions`で出力されます。タグを付ける前に、READMEの例に書かれた前回のバージョンを探してください。

```sh
grep -n 'A\.B\.C' README.md
```

`gh attestation verify`の例のファイル名と、`comport --version`の出力例が見つかります。どちらも`X.Y.Z`に書き換えてPRを作り、CIが通ったらマージしてください。

## 2. タグを付ける前に確認する

mainの最新の状態を取得し、先頭のコミットを表示します。

```sh
git fetch origin
git log --oneline -1 origin/main
```

表示されたコミットが手順1のPRのマージコミットであることを確認してください。

続いて、タグに記録される名前とメールアドレス、署名鍵の設定を表示します。

```sh
git var GIT_COMMITTER_IDENT
git config --show-origin user.signingkey
```

表示された値がリリースに使う名前、メールアドレス、署名鍵と一致することを確認してください。

## 3. タグを付けてpushする

```sh
git tag -s vX.Y.Z -m "Releasing vX.Y.Z" origin/main
git cat-file tag vX.Y.Z
git push origin vX.Y.Z
```

pushする前に、`git cat-file`の出力で3点を確認してください。対象のコミット、taggerの名前とメールアドレス、`BEGIN PGP SIGNATURE`の行です。タグをpushすると、Releaseワークフローが始まります。

## 4. 公開されたリリースを検証する

ワークフローの完了を待ち、Releaseのimmutable設定を表示します。

```sh
gh run list --workflow release.yml --limit 1
gh run watch <run-id> --exit-status
gh api repos/windymelt/comport/releases/tags/vX.Y.Z -q '.immutable'
```

`true`が表示されたら、バイナリを1つダウンロードして検証してください。

```sh
gh release download vX.Y.Z -R windymelt/comport -p checksums.txt -p comport-X.Y.Z-x86_64-linux
sha256sum --check --ignore-missing checksums.txt
gh attestation verify comport-X.Y.Z-x86_64-linux --repo windymelt/comport
chmod +x comport-X.Y.Z-x86_64-linux
./comport-X.Y.Z-x86_64-linux --version
```

各コマンドがエラーなく終わり、`--version`が`comport X.Y.Z`を出力すれば、リリースは完了です。
