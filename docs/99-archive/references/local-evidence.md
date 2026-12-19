# 本地测试证据索引

[引用核对结果](../../00-standards/README.md) · [历史归档](../README.md)

105 处引用指向 102 个不同的备份目标。每个目标均在本机未跟踪资料备份中找到，逐文件 SHA-256 与该备份的 inventory.csv 一致。此处仅确认副本与备份清单一致，不对原始测试重新判定。

## 如何查看

本机备份在主工作树的 `SDK/untracked-dev-a213e08a/` 下。下方路径相对于这份备份。其他设备需要同一份受控副本，仅有 Git 仓库时无法打开原件。不要将含转写、设备信息或本地配置的原始材料直接上传。

在任一关联工作树用 PowerShell 定位。把 $item 的值换成对应条目的相对路径。

~~~powershell
$main = Split-Path -Parent (git rev-parse --path-format=absolute --git-common-dir)
$root = Join-Path $main 'SDK/untracked-dev-a213e08a'
$item = 'docs/qa/navigation-asr-runs/20261121-navigation-interruption'
$path = Join-Path $root $item
if (Test-Path -LiteralPath $path -PathType Container) {
    Get-ChildItem -LiteralPath $path -File -Recurse
} else {
    Get-FileHash -Algorithm SHA256 -LiteralPath $path
}
~~~

目录项给出文件数量和总字节数，逐文件摘要按目录前缀查询备份清单。单文件条目给出原始字节的 SHA-256。部分文件同时出现在目录和单文件条目中。

## ev-001

`docs/qa/navigation-asr-runs/20261121-navigation-interruption`

目录 · 63 个文件 · 2701432 字节

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-002

`docs/qa/navigation-runtime-cases-v1.json`

文件 · 2021 字节 · SHA-256 `76c5c95d1a418819ee8197a9f9a5dddc64e834d4cce83e3309b1e5dc14aab28c`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-003

`docs/qa/navigation-asr-runs/2026-11-21T05-56-24.482Z-score.json`

文件 · 61557 字节 · SHA-256 `e7d23ee9d528d05318f7e1c67b17e2b797987f10f4affb337b713f2a7ede6913`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-004

`docs/qa/navigation-asr-runs/2026-11-21T05-29-57.382Z-failure.json`

文件 · 100 字节 · SHA-256 `6829e654ab99f7fa09a41fd59c63de643d469b48e7ce234ea7770d4bdffd0d0c`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-005

`docs/qa/navigation-benchmark-runs/2026-11-21T05-28-18.238Z-339a159.json`

文件 · 64678 字节 · SHA-256 `17b87ddc2bc86aceeab3dd40d8a2993757d9ef2d48572430be2fb651b5ab8b1f`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-006

`docs/qa/navigation-route-runs/2026-11-21T05-29-00.220Z-339a159.json`

文件 · 5053 字节 · SHA-256 `7b38b236c5f556d5d203a2ecc443a9f4c5feca1db50e7afd5d278348373ff9f3`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-007

`docs/qa/navigation-voice-runs/2026-11-21T05-29-00.810Z-339a159.json`

文件 · 4974 字节 · SHA-256 `da515dd50c7c67916e3d9ad857299f7fcaaa95ad32c374b2887a620ba72a2992`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-008

`docs/qa/navigation-asr-runs/20261121-navigation-interruption/timing-final-gate/cloud-statistics.json`

文件 · 349 字节 · SHA-256 `2cfb3926bca32618b0c12f37587e0f42dfa166a582ce5c41e16b4a019588b2f5`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-009

`docs/qa/navigation-asr-runs/20261121-navigation-interruption/capture-clock-summary.json`

文件 · 1135 字节 · SHA-256 `33db4dc969c8aec6150f6b83cee3f293960156123ec5b22bbdc56acf3164ced1`

引用文档：[navigation-interruption-execution-2026-11-21.md](../navigation-interruption-execution-2026-11-21.md)

## ev-010

`docs/qa/navigation-asr-runs/20261120-system-aec/wake-auth-diagnosis.json`

文件 · 1204 字节 · SHA-256 `2481b47915ac68790c9225d94584429939dc09d170969292888b97031dfd6936`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-011

`docs/qa/navigation-asr-runs/20261120-system-aec/build-identity.json`

文件 · 9983 字节 · SHA-256 `d2bb5eaa5519a97ff7d16fb68a8d043cb15c553c6f6adddd05d3843e2fc14266`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-012

`docs/qa/navigation-asr-runs/20261120-system-aec/final-full-regression.txt`

文件 · 37326 字节 · SHA-256 `d06715bc77c09f4ff9c5f3cb603c238037ec3e96102582af71d91ecb501c0056`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-013

`docs/qa/navigation-asr-runs/20261120-system-aec/unit-summary.json`

文件 · 3602 字节 · SHA-256 `8550a1faee801ad62008907400398fb079bcd670a5be2f5e71a5d0d681dcf6d7`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-014

`docs/qa/navigation-asr-runs/2026-11-20T14-31-23.553Z-score.json`

文件 · 61578 字节 · SHA-256 `b4369fcb4a0c4415631f620700d33d7ef9f69bc8b0ca44c5735bf1a90277ab5b`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-015

`docs/qa/navigation-asr-runs/2026-11-20T14-31-23.553Z-raw.json`

文件 · 32214 字节 · SHA-256 `da02937d0bd2a976396eb89d72fdc4360a35ca9bd8c504f1bcf83bd6f311d965`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-016

`docs/qa/navigation-asr-runs/20261120-system-aec/dev-identity.json`

文件 · 1426 字节 · SHA-256 `406394aa844eac2eea4875641f1af7e9af37b5a88e85ff55b298a3176b3656d9`

引用文档：[navigation-open-system-aec-2026-11-20.md](../navigation-open-system-aec-2026-11-20.md)

## ev-017

`docs/qa/navigation-benchmark-runs/2026-11-22T05-20-47.977Z-339a159.json`

文件 · 115060 字节 · SHA-256 `f371434d5bac54152ec9b830d39869faf51e72f81b644cc66e2a6f8d160ad1c8`

引用文档：[navigation-visit-purpose-2026-11-22.md](../navigation-visit-purpose-2026-11-22.md)

## ev-018

`docs/qa/navigation-route-runs/2026-11-22T05-22-04.001Z-339a159.json`

文件 · 5238 字节 · SHA-256 `947b977f12511fffa4361d5fc03a7cb31e61798eca654215b76a1f624c383ce6`

引用文档：[navigation-visit-purpose-2026-11-22.md](../navigation-visit-purpose-2026-11-22.md)

## ev-019

`docs/qa/navigation-voice-runs/2026-11-22T05-22-04.668Z-339a159.json`

文件 · 16756 字节 · SHA-256 `29bd414896e4de404a7f45a622aa45e9a4add91a8ce645f46a6141024b00956e`

引用文档：[navigation-visit-purpose-2026-11-22.md](../navigation-visit-purpose-2026-11-22.md)

## ev-020

`docs/qa/navigation-purpose-runs/20261122-visit-purpose/cache-final-gate/verification-summary.json`

文件 · 17445 字节 · SHA-256 `0693f66354e29a40bb8355ed00fa27c5dd390b29b238534603dd58f287d2e3a6`

引用文档：[navigation-visit-purpose-2026-11-22.md](../navigation-visit-purpose-2026-11-22.md)

## ev-021

`docs/qa/navigation-purpose-runs/20261122-visit-purpose/trace-gate.json`

文件 · 2761 字节 · SHA-256 `54a3c206a182cf8ca00d2f6c8b1768afe485657783517da23fdfcddfc77e5df0`

引用文档：[navigation-visit-purpose-2026-11-22.md](../navigation-visit-purpose-2026-11-22.md)

## ev-022

`docs/qa/navigation-asr-runs/20261121-wake-amap/apk-identity.json`

文件 · 421122 字节 · SHA-256 `a65317f583c9192da3d1334b49d77d1ec2d44a4e4ec736c427fe8341cfc45b89`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-023

`docs/qa/navigation-asr-runs/20261121-wake-amap/device-wake.json`

文件 · 605 字节 · SHA-256 `c00bfef6f3b7230e9b0a9a15a702d9b246be2db2ca3486fa3d32be05de9d5da4`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-024

`docs/qa/navigation-asr-runs/20261121-wake-amap/device-amap.json`

文件 · 479 字节 · SHA-256 `76ed2f9b1fab6c36efa1fb7c752da1eef3edd0ad8d54f80fa40be958dc9324e4`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-025

`docs/qa/navigation-asr-runs/20261121-wake-amap/device-app-stable.json`

文件 · 8288 字节 · SHA-256 `d3396d079ac382a88eabb4a18cb7df8b9dd2b944d35b9b5c4c7e87e7c717cb87`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-026

`docs/qa/navigation-asr-runs/2026-11-21T04-08-09.325Z-raw.json`

文件 · 32184 字节 · SHA-256 `8674a675c8ece5937270bfdf29186a627aeb6d48d4cf0f4e1a9cb63eab1fa7d5`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-027

`docs/qa/navigation-asr-runs/2026-11-21T04-08-09.325Z-score.json`

文件 · 61627 字节 · SHA-256 `e389e2c675057a757f363af0a52581e3c1ad2e7dc414cdc49922a5747d10c075`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-028

`docs/qa/navigation-asr-runs/20261121-wake-amap/offline-summary.json`

文件 · 350 字节 · SHA-256 `69bf2760b9f2f07eea807fa162eea6e03600002b48f8a9e9feefcc6bded2fc8d`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-029

`docs/qa/navigation-benchmark-runs/2026-11-21T03-20-54.533Z-339a159.json`

文件 · 64652 字节 · SHA-256 `2bde9f63d09fc4881f7852096ff07d29132529c53da59dcb939191f91f8314b3`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-030

`docs/qa/navigation-route-runs/2026-11-21T03-21-41.783Z-339a159.json`

文件 · 5053 字节 · SHA-256 `2039f1033f60b8a1bd2fc6fb51ec08e312831c3cb8cbf5b255608b44f14950f3`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-031

`docs/qa/navigation-voice-runs/2026-11-21T03-21-42.465Z-339a159.json`

文件 · 4975 字节 · SHA-256 `c0ffe8877ad4bc0b2c2cc59e011428659bce3cc5fb7e5fb7645e805225240237`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-032

`docs/qa/navigation-asr-runs/20261121-wake-amap/cloud-statistics.json`

文件 · 350 字节 · SHA-256 `a7aa9c0ece993085b29a6343f63d0344e5a2250cb8cc109bf92cce153cfe6e25`

引用文档：[navigation-wake-amap-2026-11-21.md](../navigation-wake-amap-2026-11-21.md)

## ev-033

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-build-identity.json`

文件 · 748 字节 · SHA-256 `752c4406e24a5ed228bd8312e6955301b053395e2eaf3e76fd6b0345142883a0`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-034

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-native-receipt.json`

文件 · 823 字节 · SHA-256 `b638ad9d36ceccb75a02b5aeff1d15d9248965bca67d33bfdfcaa4233031ac0b`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-035

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-app-results.json`

文件 · 8287 字节 · SHA-256 `ec650fc0e042802b3ca4e3101d9781ddf42353d4ea3b2f7d77b6c9817598b6cb`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-036

`docs/qa/navigation-asr-runs/2026-11-14T10-30-04.481Z-score.json`

文件 · 61440 字节 · SHA-256 `648d46e8990e4636275d7eebf500e6d277b2f4dbc81f51de46e4b41c26a19a29`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-037

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-unit-summary.json`

文件 · 3552 字节 · SHA-256 `234ffecc5917582c5139649081be8b1190f97e3176276739b6f9addd9ade795a`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-038

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-wsl-model-tests.txt`

文件 · 566 字节 · SHA-256 `153eec00dad78a2fa42036ff1146ef585ee12437ce4fc577f9dd0b58eccaecb9`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-039

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-native-tool-tests.txt`

文件 · 4224 字节 · SHA-256 `26eb8a454164d7d88eedc630c6431875950f9c85a9f497dc4a676ece9bab3595`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-040

`docs/qa/navigation-benchmark-runs/2026-11-14T10-28-20.308Z-339a159.json`

文件 · 60906 字节 · SHA-256 `8e2cf4920580ef5bda0a88380b76a093046a61105012f5fb122ebdff68159057`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-041

`docs/qa/navigation-benchmark-runs/2026-11-14T10-30-36.702Z-339a159.json`

文件 · 64608 字节 · SHA-256 `91ade0d8be148a6f09a129798db8d6426b9d07534da42fb6b4520200741a09ed`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-042

`docs/qa/navigation-route-runs/2026-11-14T10-29-03.391Z-339a159.json`

文件 · 5238 字节 · SHA-256 `40d198533300493ea6e963a68dd75d05b5d0b01eb518119b60dd3b417051423d`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-043

`docs/qa/navigation-voice-runs/2026-11-14T10-29-03.997Z-339a159.json`

文件 · 6365 字节 · SHA-256 `a0bea8d51bd5e5e8cf2ee7bf0c77d971acadb7df7f5615f76de0368faa762c58`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-044

`docs/qa/navigation-asr-runs/20261114-windows-device/development-final-cloud-statistics.json`

文件 · 349 字节 · SHA-256 `767985ee8547b6814c1e090ebcf44bd8c5c125dc85f2f7bb1ad76a6909cad536`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-045

`docs/qa/navigation-asr-runs/20261114-windows-device/post-aec-gain-double-talk.txt`

文件 · 8140 字节 · SHA-256 `66dfbc2d02b254e9534c1b33d1391461dcd0ee10c9ecee2b0d06f2b7003aaf75`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-046

`docs/qa/navigation-asr-runs/20261114-windows-device/coordinator-speaker-only.txt`

文件 · 1093 字节 · SHA-256 `622fd81f871e57c104af9848965b00bb3e95c1aa0648afb1d114c8f19e005c88`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-047

`docs/qa/navigation-asr-runs/20261114-windows-device/coordinator-double-talk.txt`

文件 · 4522 字节 · SHA-256 `f01fdfdef2e93cfe761cd67634f002024d4134cd572cdc4ed1d26ada4f463696`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-048

`docs/qa/navigation-asr-runs/20261114-windows-device/coordinator-window-double-talk.txt`

文件 · 4616 字节 · SHA-256 `db2890585c127322ffe3bce626f2fdfc7dff7d1475f6bbca5b76bb4828674c66`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-049

`docs/qa/navigation-asr-runs/20261114-windows-device/coordinator-standalone-human.txt`

文件 · 5020 字节 · SHA-256 `cd140642a371e10f203218f797a15bcbfa2b203e3c40ee8fd1fa05aac3533fcd`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-050

`docs/qa/navigation-asr-runs/2026-11-14T08-54-55.612Z-raw.json`

文件 · 32004 字节 · SHA-256 `d3e094e55b476746fa7b7495585079437f2561f0b602b762cee95e80498d82bc`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-051

`docs/qa/navigation-asr-runs/2026-11-14T08-54-55.612Z-score.json`

文件 · 61259 字节 · SHA-256 `8544cd48f30ccf2b9b1ca7c2375a693f28c7c0a1a84348841ca87612eafd9ea1`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-052

`docs/qa/navigation-asr-runs/2026-11-14T08-54-55.612Z-instrumentation.txt`

文件 · 79 字节 · SHA-256 `83b252a92db2b9caee1dbcdac00d652677bca98f2ca33bc19fd1d286948501d3`

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-053

`docs/qa/navigation-asr-runs/20261114-windows-device`

目录 · 64 个文件 · 326425 字节

引用文档：[navigation-windows-sensevoice-acceptance-2026-11-14.md](../navigation-windows-sensevoice-acceptance-2026-11-14.md)

## ev-054

`docs/qa/navigation-dm-review-runs/20261202/20261202-095445-494-output.txt`

文件 · 428 字节 · SHA-256 `b43867d451f3dd74b75148203f6601c6c0cfeace419bb74bd817fb42f3b01819`

引用文档：[README.md](../qa/navigation-dm-review-runs/20261202/README.md) · [2026-12-02-dm-context-boundaries-design.md](../../superpowers/specs/2026-12-02-dm-context-boundaries-design.md)

## ev-055

`docs/qa/navigation-dm-review-runs/20261202/20261202-095445-494-source-hashes.json`

文件 · 2220 字节 · SHA-256 `73dd0518b11a37f389aa4438d62213bbc68291907cbecbaebbab92b502453dc3`

引用文档：[README.md](../qa/navigation-dm-review-runs/20261202/README.md) · [2026-12-02-dm-context-boundaries-design.md](../../superpowers/specs/2026-12-02-dm-context-boundaries-design.md)

## ev-056

`docs/qa/navigation-dm-review-runs/20261202/DmAuditProbe.kt`

文件 · 2803 字节 · SHA-256 `56fc527b33e6859893684542c69704ef21bf3f9c8de4c81d71108d7adc2ad9a2`

引用文档：[README.md](../qa/navigation-dm-review-runs/20261202/README.md)

## ev-057

`docs/qa/navigation-dm-review-runs/20261202/run-probe.ps1`

文件 · 2823 字节 · SHA-256 `0697c8b8fc83091b3111231025e3755d5ae02e0e7be1327b3dff52421c4b10f7`

引用文档：[README.md](../qa/navigation-dm-review-runs/20261202/README.md) · [2026-12-02-dm-context-boundaries-design.md](../../superpowers/specs/2026-12-02-dm-context-boundaries-design.md)

## ev-058

`docs/qa/navigation-test-first-runs/20261122-catalogue/test-first-evidence.json`

文件 · 2445 字节 · SHA-256 `7907694b411de8f3b1d18e94c39c7db55959725633c2ef4937b4dfd40f8157b1`

引用文档：[navigation-test-first-plan.md](../../navigation-test-first-plan.md)

## ev-059

`docs/qa/navigation-dm-review-runs/20261203-t1/offline.json`

文件 · 530 字节 · SHA-256 `ad20825b244cadaca9f4d3c311d6315e0c6eabc20fac6e00a7e71aaec87a6a2c`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-060

`docs/qa/navigation-dm-review-runs/20261203-dm-transcript-freeze`

目录 · 13 个文件 · 23628 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-061

`docs/qa/navigation-dm-review-runs/20261203-passenger-upload`

目录 · 13 个文件 · 23393 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-062

`docs/qa/navigation-asr-runs/2026-12-03T14-42-27.786Z-score.json`

文件 · 61460 字节 · SHA-256 `4325ae002b2a4614f49ea5a9b4cc5e2b3c35b214d02f70a473370fbb93813786`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-063

`docs/qa/navigation-asr-runs/2026-12-03T14-42-12.119Z-score.json`

文件 · 51808 字节 · SHA-256 `1800ef14310e281b70e58e9f57adb98d7813946cc7bd268a6f725aeb249e9a6c`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-064

`docs/qa/navigation-dialogue-runs/2026-12-03T15-29-08.404Z-339a159.json`

文件 · 12275 字节 · SHA-256 `bec8321ca7cb9e56ac8ef48723d63ce58b346bd5288c630408f34bfda4395308`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-065

`docs/qa/navigation-dm-review-runs/20261203-business-submission/business-submission-offline.json`

文件 · 3976 字节 · SHA-256 `8bdf217a6188c48dacb8074861e9373370048032c2e1de6fd0e34a707d1f4c28`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-066

`docs/qa/navigation-dm-review-runs/20261203-candidate-ui-identity`

目录 · 14 个文件 · 27608 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-067

`docs/qa/navigation-dm-review-runs/20261203-business-operation-wire`

目录 · 24 个文件 · 126001 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-068

`docs/qa/navigation-dm-review-runs/20261204-eng08/eng08.xml`

文件 · 497 字节 · SHA-256 `a43036fe9c8d0115be4564e834fb829e31a8d7f88d6fb8e0a1aae8a8f1f9f4d2`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-069

`docs/qa/navigation-asr-runs/2026-12-03T16-06-32.863Z-score.json`

文件 · 51680 字节 · SHA-256 `6f1532297080ad7309e78084d8d2837d89f42dea96c22c7d39b643f46a68f392`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-070

`docs/qa/navigation-asr-runs/2026-12-03T16-06-48.168Z-score.json`

文件 · 61523 字节 · SHA-256 `24468535c9eaff91f2e57e83a161a3eec39e1f3cb5a2f637c3298c83375fb765`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-071

`docs/qa/navigation-dm-review-runs/20261204-stream-end/voice-engine-host.xml`

文件 · 8115 字节 · SHA-256 `6c09ccaa0be5bd3fe794c44fa1b8fc5851248ed8e649e84ca41b3d1eee89753c`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-072

`docs/qa/navigation-dm-review-runs/20261204-stream-end`

目录 · 18 个文件 · 43329 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-073

`docs/qa/navigation-dm-review-runs/20261204-playback-host`

目录 · 20 个文件 · 37976 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-074

`docs/qa/navigation-dm-review-runs/20261204-temperature-answer`

目录 · 19 个文件 · 43445 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-075

`docs/qa/navigation-dm-review-runs/20261204-draft-transcript-revision`

目录 · 18 个文件 · 35457 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-076

`docs/qa/navigation-dm-review-runs/20261204-memory-snapshot`

目录 · 17 个文件 · 33729 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-077

`docs/qa/navigation-dm-review-runs/20261204-proposal-memory`

目录 · 17 个文件 · 33966 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-078

`docs/qa/navigation-dm-review-runs/20261204-request-memory`

目录 · 28 个文件 · 138842 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-079

`docs/qa/navigation-dm-review-runs/20261204-device-acoustics`

目录 · 22 个文件 · 39553 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-080

`docs/qa/navigation-asr-runs/2026-12-03T16-50-57.226Z-score.json`

文件 · 51858 字节 · SHA-256 `7f215eb3809fb48d04f593cdeb0a88ad686b49a198ba81c6a632196d4ebec57f`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-081

`docs/qa/navigation-asr-runs/2026-12-03T16-52-59.366Z-score.json`

文件 · 61475 字节 · SHA-256 `33db8b1b210b59b41f1b5cc12de54fc4fe58382cbbd146eb95f0975eb88fe705`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-082

`docs/qa/navigation-asr-runs/2026-12-03T16-55-19.172Z-score.json`

文件 · 51517 字节 · SHA-256 `ca5d68022314b365e22a8745572d3885ad4632b2a4e7c23ad2863ee9c7933069`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-083

`docs/qa/navigation-dm-review-runs/20261204-winner-recheck`

目录 · 18 个文件 · 45924 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-084

`docs/qa/navigation-dm-review-runs/20261204-dm-binding`

目录 · 18 个文件 · 45895 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-085

`docs/qa/navigation-dm-review-runs/20261204-dialogue-host`

目录 · 18 个文件 · 46548 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-086

`docs/qa/navigation-dm-review-runs/20261204-capture-events`

目录 · 25 个文件 · 78213 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-087

`docs/qa/navigation-asr-runs/2026-12-03T17-13-26.971Z-failure.json`

文件 · 101 字节 · SHA-256 `22a6ab455bd897c88c3f5ee2eb03f519136d5ee0aedf8d5bf2582843688ca5b2`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-088

`docs/qa/navigation-asr-runs/2026-12-03T17-23-58.375Z-score.json`

文件 · 61585 字节 · SHA-256 `dca4de9812fc4ea97095f86254eeef01b2e5c0748c7e36198e95c369712aab6e`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-089

`docs/qa/navigation-dm-review-runs/20261204-legacy-capture`

目录 · 20 个文件 · 52259 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-090

`docs/qa/navigation-dm-review-runs/20261204-temperature-replacement`

目录 · 18 个文件 · 46283 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-091

`docs/qa/navigation-dm-review-runs/20261204-scope-audit`

目录 · 17 个文件 · 57160 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-092

`docs/qa/navigation-dm-review-runs/20261204-submission-audit`

目录 · 15 个文件 · 37120 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-093

`docs/qa/navigation-dm-review-runs/20261204-navigation-ui-audit`

目录 · 18 个文件 · 48117 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-094

`docs/qa/navigation-dm-review-runs/20261204-provisional-memory`

目录 · 20 个文件 · 63220 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-095

`docs/qa/navigation-dm-review-runs/20261204-asr-proxy`

目录 · 21 个文件 · 65622 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-096

`docs/qa/navigation-dm-review-runs/20261204-candidate-events`

目录 · 41 个文件 · 119088 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-097

`docs/qa/navigation-dm-review-runs/20261204-engine-facade`

目录 · 21 个文件 · 56942 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-098

`docs/qa/navigation-dm-review-runs/20261204-decoder-capture/capture-host/production-asr.json`

文件 · 8288 字节 · SHA-256 `9cd16bd85a76e736b97d7b2d8f62f2532cd075100eaefb716d8bdbea6fe3fedf`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-099

`docs/qa/navigation-asr-runs/2026-12-04T11-42-21.197Z-score.json`

文件 · 52297 字节 · SHA-256 `2c7e358c8d12e83712ddaac82a103039668f098727310f7ee641584fd24173bf`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-100

`docs/qa/navigation-asr-runs/2026-12-04T11-42-36.501Z-score.json`

文件 · 61958 字节 · SHA-256 `ad2f7332e7bf19c9fcebc7f08d87919e9a61744355ba70ce6d43d25472f7511a`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-101

`docs/qa/navigation-dm-review-runs/20261204-human-doubletalk/instrumentation.txt`

文件 · 817 字节 · SHA-256 `cfe8115bf7fa55098ccfdaccbd8f215dc56aec9f09b2e325f60916dd4a2ffb37`

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)

## ev-102

`docs/qa/navigation-dm-review-runs/20261204-deepseek-search`

目录 · 15 个文件 · 31106 字节

引用文档：[2026-12-03-voice-engine-dm-business.md](../../superpowers/plans/2026-12-03-voice-engine-dm-business.md)
