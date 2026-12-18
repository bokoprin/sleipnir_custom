# Sleipnir Lite プロジェクト運用ルール

このディレクトリ配下で作業する際は、以下のルールを必ず遵守すること。

## 1. 更新時のバージョンアップ
アプリを更新して APK をビルドする際は、毎回必ずバージョンを上げる。
- `android/app/build.gradle.kts`: `versionCode` を +1 し、`versionName`（例: `1.0.0` → `1.0.1`）を更新する。
- `rust-core/Cargo.toml`: `version` を `versionName` に合わせて更新する。
- `build-apk.ps1`: 出力 APK 名 `SleipnirLite-v<versionName>-arm64-v8a.apk` を新バージョンに更新する。

## 2. Git 管理
- 変更は意味のある単位で `git add` / `git commit` しながら進める。

## 3. Codex CLI レビュー
- 実装・修正の完了後は毎回 `codex` CLI（`gpt-6.3-astra` / `model_reasoning_effort="medium"`）にコードレビューを依頼する。
- 重要な指摘事項は修正し、`cargo test` と `build-apk.ps1` を再実行して検証する。

## 4. Google Drive への APK 配置
- ビルドした最新版 APK は Google Drive の `android` フォルダ（ID: `1K8kJPkciawBOrhDod8JE4IX00fbhdLVt`）にアップロードする。
