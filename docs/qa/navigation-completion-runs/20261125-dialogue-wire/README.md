# 类型化业务对话传输 v1

批次9完成类型化提议、事件、回执、固定输入上下文，以及真实Java/Kotlin回复流水线。新能力默认关闭；业务服务及应用采用消费者在下一批接线，不能将本批称为完整DM验收。

六类directive经过Java Reply、OnlineSpeechResult、SegmentResult、GatewayDownlink及Android解析、云端候选、ResponseDispatcher完整保留。分发前校验当前轮；补槽/选择/确认交业务端口，不触发普通BusinessHandler。事件关联不能占用音频等待槽；新kind必须协商，旧连接能力不继承。

55个公共共享样例由真实双端解析器执行，涵盖正常、失败、边界及非法组合。分别保留server-codec-red、server-runtime-red及android系列RED。审查发现CLOSE.reason两端规则不同，增加2条共享RED后统一；禁止强制类型转换、非法坐标、重复候选和混合身份。独立复审无剩余P1/P2。

完整回归重复发现既有hello清理竞态：连接从map移除后，阻塞的上游取消延迟归还配额。两条真实handler测试确定性RED后修复，连接移除和配额记账一起完成，外部取消仍在锁外；销毁复用相同清理路径。原超时断言未放宽。失败与修复见connection-cleanup-*；独立复审通过。

## 已运行

- 服务端802项通过（server-verified.txt）；Android JVM542项通过（android-verified.txt）：core42/client47/business129/engine32/app292。未改模块使用Gradle有效缓存。
- QA57项通过；业务基准清单v17保留全部旧套件，新增wire专项及55共享样例。
- 新目标APK在模拟器覆盖安装，依赖检查通过；真实NavigationRuntime配受控地图端口20项通过（53.364秒），真实高德推荐及第二路线静音启动2项通过（38.194秒）。不等于驾驶或连续GPS引导验收。
- 实际dev完整文本53（47功能+6边界）、官方路线3、合成语音及关联8、只读统计3通过。文本平均1377ms/P95 2620ms/最大2748ms。各版本/场景/渠道分开见full-gate.json。

dev release `b67bd953f2626ebef67030d3372b83bb88fa3e50`，gateway SHA256 `5ee571a0b87b207f481193c33e57a7973313798bb699e9447b6bb6452303ffa6`。源指纹及逐文件身份保留。目标APK SHA256 `0dfe5c099b8f838442ba850650b007f499585042792ee5ce9e8e737de79c0b63`；测试APK `8fcad333b3d0f9b6db4fb7a606208e091ad440588a8e83293ea41fa8dc33f99b`。本地与实际安装SHA匹配，见emulator-apk-identity.json。

Gradle两次最终构建卡在本机native filesystem enumeration，保留日志及SDK私有线程诊断，关闭可选文件监听后完整重跑通过。没有降低业务超时或测试断言。本批未改本地识别模型/采集/端点/打断，未做真人语音或驾驶，旧ASR基线未覆盖。

下一步连续完成业务服务、两语音后端与网关、客户端期待/采用/回执，再执行新旧完整门禁。
