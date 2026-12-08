# 个人自用 Release 操作

## Android 更新检查要求

`AppUpdate.kt` 通过 GitHub Latest Release 的直链读取 `orbis.apk.version.json`，再按其中的 `version` 下载同一个版本标签下的 `orbis.apk`。发布时上传以下固定资产名：

- `orbis.apk`
- `orbis.apk.sha256`
- `orbis.apk.version.json`

`orbis.apk.version.json` 必须包含：

```json
{"version":"0.1.67","versionCode":68,"sha256":"<64 位小写 SHA-256>"}
```

上传自定义名称（例如 `Orbis-0.1.67-personal-debug.apk`）不会被手机的更新检查识别。

## 个人 Android 发布

个人自用可以直接构建 Debug APK，不需要正式 Release keystore：

```powershell
Set-Location android
./gradlew.bat :app:assembleDebug
```

把 `app/build/outputs/apk/debug/app-debug.apk` 复制为 `orbis.apk`，生成校验文件和版本元数据后上传：

```powershell
gh release upload v<version> orbis.apk orbis.apk.sha256 orbis.apk.version.json --clobber
```

发布前确认：

1. `versionCode` 大于手机当前版本；
2. Release 不是 draft 或 prerelease；
3. 三个固定资产都处于 `uploaded`；
4. 元数据中的 SHA-256 与 `orbis.apk` 一致。

Debug 签名包不能覆盖正式签名包；个人手机已有正式版时，先卸载旧版再安装。
