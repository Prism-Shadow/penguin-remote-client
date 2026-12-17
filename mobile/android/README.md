# Penguin Remote for Android

Android 原型通过原生 WebView 打开现有的 Penguin Go 登录。登录后，App 直接进入当前账号的可用 Harness 隧道。电脑端需要先在 Penguin Remote 中开启远程访问。

任务完成通知、断线监测和语音授权需要支持 `WEB_MESSAGE_LISTENER` 和 `DOCUMENT_START_SCRIPT` 的 Android System WebView。版本不支持时，App 会提示更新 WebView。

使用 JDK 17 或更新版本、Android SDK Platform 35 和 Build Tools 35.0.0。可以在 Android Studio 中打开 `mobile/android`，使用 Device Manager 运行 API 28 或更新的虚拟设备。也可以从本目录在 PowerShell 构建并安装调试版：

```powershell
.\gradlew.bat :app:assembleDebug
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```
