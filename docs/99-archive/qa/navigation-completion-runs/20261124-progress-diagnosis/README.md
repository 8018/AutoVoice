# 模拟器外部GPS进度诊断

使用API30 x86_64模拟器及ARM64翻译，公开天安门路线、静音，无真人语音或驾驶。

`initial/match/foreground/coherent/gps-provider-probe` 保留失败原始输出。前台对照确认Activity有焦点；连续轨迹以5m/s、1Hz注入；GPS provider对照获得39次路线匹配定位，但三种外部GPS对照均无SDK原始NaviInfo。原8秒门限未放宽。

`sdk-simulation` 仅供应方内置模拟导航通过：0次外部注入，51次定位、1次NaviInfo，pathId匹配。它证明SDK可发进度，不能代替生产GPS、持续驾驶或行中更新验收。该次原始JSON的positionSource/trajectory为继承的旧标签；应以vendorSimulation=true和injectedPositions=0为准，原始证据不改写。

目标/测试APK身份及依赖见apk-identity.json。离线见build-and-offline.txt、qa.txt；full-gate.json记录实际dev版本及文本53、路线3、合成语音8、只读统计3全部通过。未修改生产逻辑。E02–E05真实提交和F04供应方停止确认仍受阻。
