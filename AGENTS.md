# Sleipnir Lite プロジェクト運用ルール

このディレクトリ配下で作業する際は、以下のルールを必ず遵守すること。

## 1. 更新時のバージョンアップ
アプリを更新して APK をビルドする際は、毎回必ずバージョンを上げる。
- `android/app/build.gradle.kts`: `versionCode` を +1 し、`versionName`（例: `1.0.0` → `1.0.1`）を更新する。
- `rust-core/Cargo.toml`: `version` を `versionName` に合わせて更新する。
- `build-apk.ps1`: 出力 APK 名 `SleipnirLite-v<versionName>-arm64-v8a.apk` を新バージョンに更新する。

## 2. Git 管理
- 変更は意味のある単位で `git add` / `git commit` しながら進める。

## 3. Google Drive への APK 配置（Android アプリ作成・更新時のみ）
- Android アプリを作成・更新して APK をビルドしたときのみ、最新版 APK を Google Drive の `android` フォルダ（ID: `1K8kJPkciawBOrhDod8JE4IX00fbhdLVt`）にアップロードする。
- 新しいバージョンの APK をアップロードする際は、同じアプリの以前バージョンの APK を削除（ゴミ箱移動）する。
