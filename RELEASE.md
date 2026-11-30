# リリース手順

`v*`タグをpushすると、`.github/workflows/release.yml`が4ターゲットのバイナリをビルドし、GitHub Releaseを公開する。このリポジトリはimmutable releaseを有効にしている。公開したReleaseのタグと添付ファイルは変更できず、Releaseを削除しても同じタグ名は再利用できない。タグをpushする前に、以下の手順を順に確認すること。

以下の例では、リリースするバージョンを`X.Y.Z`、前回のバージョンを`A.B.C`とする。

## 1. READMEのバージョン表記を更新する

READMEは`--agent-instructions`用にバイナリへ埋め込まれる。タグを付ける前に、READMEに書かれた例のバージョンを更新しておく。

```sh
grep -n 'A\.B\.C' README.md
```

対象は、`gh attestation verify`の例のファイル名と、`comport --version`の出力例である。更新したらPRを作り、CIが通ってからマージする。

## 2. タグを付ける前に確認する

```sh
git fetch origin
git log --oneline -1 origin/main
```

`origin/main`の先頭が、手順1のPRのマージコミットであることを確かめる。

タグには署名を付ける。taggerと署名鍵が意図したものかを確かめる。

```sh
git var GIT_COMMITTER_IDENT
git config --show-origin user.signingkey
```

## 3. タグを付けてpushする

```sh
git tag -s vX.Y.Z -m "Releasing vX.Y.Z" origin/main
git cat-file tag vX.Y.Z
git push origin vX.Y.Z
```

`git cat-file`の出力で、対象のコミット、tagger、`BEGIN PGP SIGNATURE`を確認してからpushする。pushした時点でReleaseワークフローが始まる。

## 4. 公開されたリリースを検証する

```sh
gh run list --workflow release.yml --limit 1
gh run watch <run-id> --exit-status
gh api repos/windymelt/comport/releases/tags/vX.Y.Z -q '.immutable'
```

ワークフローが成功したら、バイナリを1つダウンロードして検証する。

```sh
gh release download vX.Y.Z -R windymelt/comport -p checksums.txt -p comport-X.Y.Z-x86_64-linux
sha256sum --check --ignore-missing checksums.txt
gh attestation verify comport-X.Y.Z-x86_64-linux --repo windymelt/comport
chmod +x comport-X.Y.Z-x86_64-linux
./comport-X.Y.Z-x86_64-linux --version
```

`--version`が`comport X.Y.Z`を出力すれば完了である。
