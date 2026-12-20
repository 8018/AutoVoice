# R03 同源迁移验证

基线 `cb083a84731faa2091e867e74e0641d215e23fe8`，仅修改 SkillPlatformV1Test 与本记录。**错误范围能静默生效，交 R06 裁定。** 各层一致地使用了迁移给出的错误范围，未观察到同版本平台与运行时分歧。

每个用例独占临时 SQLite。旧连接与目录版本 1，工具版本 1，草稿版本 3。生效组还将同一草稿写入 studio_active。通过服务构造触发 SkillPlatformMigrator 和 SkillManifestCompiler，再按原 ID 和版本创建候选。重复迁移逐项核对问题、切换许可、初始摘要、连接、工具、技能修订和生效清单。全程未另存技能。

| 样本 | 初始摘要 | 对齐构建后生效摘要 | 候选清单摘要 | 迁移结果 |
|---|---|---|---|---|
| umbrella@3 天气生效 | 083c2e370dbe | ce7ff347f0da | ce7ff347f0da | weather |
| umbrella@3 天气草稿 | 68847953bff3 | 240d1a112ff4 | ce7ff347f0da | weather |
| umbrella@3 含日期生效 | 1a9ac26c88ba | 9e8ce4543382 | 9e8ce4543382 | datetime，错误 |
| umbrella@3 含日期草稿 | 68847953bff3 | 240d1a112ff4 | 9e8ce4543382 | datetime，错误 |
| calendar@3 纯日期生效 | 81db66bd2c7b | 2f6817615581 | 2f6817615581 | datetime |
| mixed@3 双工具生效 | a9a2e538b920 | 791f7b94c17f | 791f7b94c17f | datetime，未消歧 |
| broken@3 缺目录 | 无 | 无 | 409 | dangling_reference |

前六组均允许切换，问题和候选 blockers 为空。天气对照仅把“按城市查询天气”改成“按城市和日期查询天气”，绑定仍只有 maps_weather。“今天几号”是天气技能的禁用该工具反例，但编译器按输入命中的范围判断正负例。错误清单上该句为 BUSINESS / datetime / explicit_target，实际可见工具 maps_weather。“上海明天会下雨吗”返回 CLARIFY / range_unavailable，候选 [weather]，无工具。双工具组问日期时同时暴露 maps_weather 和 get_current_datetime，顺序与旧绑定相反，按键排序。缺目录组保留连接及绑定，问题定位到 broken:amap-maps/maps_weather，工具数为零，重复迁移后仍无生效清单，候选返回 409“迁移存在未解决冲突，已暂停切换”。

SkillPlatformEvaluation.newlyRouted 仅判断无历史输入是否新增范围。草稿组新增从天气问题变为日期问题，生效组同范围更新均为 false。逐条比较其使用的 SkillRoutingPolicy、服务预览和运行时 SkillRequestAssembler。有效同会话“那后天呢”继承原范围，跨会话或失效为 no_match，导航归系统，聊天隔离，“查天气再播新闻”澄清顺序为 [weather, news]。预览 API 只暴露决定、原因、范围、技能及工具顺序，澄清顺序由策略与运行时比较。使用本机 FakeRuntime 提供构建信息，未调用真实网关、模型、MCP、设备或远端发布，也未跑全量 DOM-02。

## 复跑

在本分支 AutoVoiceServer 下使用 PowerShell、JDK 21.0.2。两次均强制重跑 test，以免环境变量切换复用结果。先保留第一次的 XML 再运行第二条。

~~~powershell
$env:AV_R03='1'
.\gradlew.bat :skill-manager:test --tests '*SkillPlatformV1Test.migration*' --max-workers=2 --offline --no-build-cache --rerun
Remove-Item Env:AV_R03
.\gradlew.bat :skill-manager:test --tests '*SkillPlatformV1Test' --max-workers=2 --offline --no-build-cache --rerun
~~~

本机原始输出在 `$env:TEMP/turnrc-r03`。first.log 和 first.xml 为早期 6 项中 2 红。补齐草稿反例、生效对照及顺序比较后，probe.log 和 probe.xml 为 8 项 5 过 3 红，两个 weather 期望得到 datetime，多工具未阻断。default.log 和 default.xml 为 14 项 11 过 3 隔离。XML 含完整摘要、报告和逐条决定。R06 修复后应复跑红例并解除隔离，明确断言冲突码和引用。

- probe.xml SHA-256 `6B34C7FBA67A7BE99E34D095AAD6DEAADFC178F1E76000E6E2C78C16BC2BCC5E`
- default.xml SHA-256 `866D68571B78F9660AD846D2528DFAD769EB67391BC548A381F061BD05E6E55F`
