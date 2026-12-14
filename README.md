# Viewarr Tube

A plugin for [Previewarr](https://github.com/petebutty/previewarr) that adds **native YouTube**: your YouTube Home, Subscriptions, History, Playlists and Channels inside Previewarr, played in Previewarr's own player, with resolution choice and SponsorBlock skipping.

It has no screens or icon of its own. Previewarr talks to it on the box.

## Install

In Previewarr: **Settings → System → Plugins → Viewarr Tube → Install**. Previewarr downloads the newest release from this page, checks it's signed with the same key as Previewarr, and Android asks you to confirm. Updates and removal happen in the same place.

(Installing the APK by hand works too, but Previewarr must be 0.33.0 or later to use it.)

## How it works

Viewarr Tube is built on the open-source libraries behind [SmartTube](https://github.com/yuliskov/SmartTube): [MediaServiceCore](https://github.com/yuliskov/MediaServiceCore) and [SharedModules](https://github.com/yuliskov/SharedModules), by yuliskov, under the MIT licence (copies in this repository). They're used unchanged; each release is built against the versions SmartTube itself uses at the time, so YouTube fixes made there carry over.

Like SmartTube, it talks to YouTube the way YouTube's own TV app does. YouTube doesn't officially allow this, and it isn't affiliated with or endorsed by YouTube or Google. Installing it is your choice.

## Building it

```
git clone --recurse-submodules https://github.com/petebutty/viewarr-tube
cd viewarr-tube
./gradlew :engine:assembleStstableRelease
```

`MediaServiceCore` and `SharedModules` are submodules, pinned to the versions each release was built from. `update.sh` moves them to the versions SmartTube is built from at the time. A build you sign yourself only answers apps signed with the same key, so it won't work with the released Previewarr.

## Licence

Viewarr Tube's own code: GPL-3.0 (see `LICENSE`), as Viewarr. MediaServiceCore and SharedModules: MIT (see `LICENSE-MediaServiceCore-MIT.txt` and `LICENSE-SharedModules-MIT.txt`).
