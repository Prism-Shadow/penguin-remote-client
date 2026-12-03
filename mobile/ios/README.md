# Penguin Remote for iOS

Open `PenguinRemote.xcodeproj` in Xcode 16 or later. Select the shared `PenguinRemote` scheme and an iOS 17 or later simulator. The project uses SwiftUI for the native entry and connection screens and WebKit for Harness content.

Tap **登录 Penguin Go** to sign in on the existing Penguin Go login page. The app reads the account's links from the existing `GET /api/remote/devices` endpoint and opens its active link directly. If remote access is unavailable, enable it in the desktop client and tap **重试**.

In Harness, open the sidebar's account menu and tap **远程连接**. The native connection page offers **继续使用 Harness**, **重新连接**, and **退出登录**. A rightward swipe from the left edge goes back through Harness history, then opens the connection page when there is no previous Harness page.

One WebKit data store holds the app's web sign-in and Harness sessions. The existing Gateway verifies access and handles its normal web sign-in redirect. The app clears its WebKit site data when signing out. Desktop Remote must be running with access to the local Harness.

Build without signing on macOS:

```sh
xcodebuild -project PenguinRemote.xcodeproj -scheme PenguinRemote \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath DerivedData \
  CODE_SIGNING_ALLOWED=NO build
```
