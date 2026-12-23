# JellyShort

JellyShort is a fork of [Jellyfin for Android](https://github.com/jellyfin/jellyfin-android) focused on short-video browsing.

- App name: **JellyShort**
- Package: `org.jellyfin.mobile.short` (installs alongside the official Jellyfin app)
- Releases: signed `jellyshort-v<version>.apk` files on [GitHub Releases](https://github.com/aobozhang/jellyfin-android/releases)

## Entry points

Annotated UI previews with placeholder content (no real library data):

| From the player | Folder three-dot menu | Selection menu |
| --- | --- | --- |
| ![Player entry](docs/screenshots/entry-player.png) | ![Folder menu entry](docs/screenshots/entry-folder-menu.png) | ![Selection menu entry](docs/screenshots/entry-selection-menu.png) |

## Short-video UI

| Overlay controls | Swipe up / down | Double-tap zoom | Playback source |
| --- | --- | --- | --- |
| ![Short-video overlay](docs/screenshots/short-video-controls.png) | ![Swipe up and down](docs/screenshots/short-video-swipe.png) | ![Double-tap zoom](docs/screenshots/short-video-zoom.png) | ![Playback source](docs/screenshots/short-video-source-sheet.png) |

## Features

- **Short video playback mode**: swipe up for the next video and swipe down for the previous one in the current library, folder, or subfolder.
- **Smooth follow-finger swiping**: preview the next video while dragging, pause and fade out before loading the next item, and commit on threshold or fling.
- **Full-screen double-tap zoom**: zoom up to 3x around the tap point, pan while zoomed, and use fit/fill/stretch aspect modes.
- **Picture rotation**: rotate the video in 90° clockwise steps; the angle is remembered per video.
- **Preloading and quick switching**: preload the next item and discard stale loads during fast swipes.
- **Favorite toggle**: mark or unmark the current video from the right-side control rail without leaving short-video mode.
- **Source selection**: choose the library/folder playlist in short video mode, or select **Play short video** from a folder/library's three-dot or selection menu in Jellyfin Web.
- **Standalone package and app name**: `jellyshort` is signed for this fork and uses a separate package ID (`org.jellyfin.mobile.short`).

Releases follow the latest upstream stable version with a `-short.N` suffix (for example `v2.7.3-short.1`) and publish a single signed `jellyshort-v<version>.apk` as a direct GitHub Release asset. A scheduled workflow checks for new upstream releases and attempts an automatic merge and release build.

## Build

```sh
git clone https://github.com/aobozhang/jellyfin-android.git
cd jellyfin-android
./gradlew assembleDebug
```

Install on a connected device or emulator:

```sh
./gradlew installDebug
```

The signed fork release is built with:

```sh
./gradlew :app:assembleProprietaryRelease -Pjellyfin.version=<version>
```

## Upstream

JellyShort tracks [jellyfin/jellyfin-android](https://github.com/jellyfin/jellyfin-android). Upstream documentation, translation, and support live in that repository. JellyShort is distributed under the same license as upstream; see [LICENSE.md](LICENSE.md).
