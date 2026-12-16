# 语音质量对账与压测

需要 JDK 21 和 Python 3，使用标准库。以下命令从仓库根目录在 PowerShell 执行。

```powershell
python -B -m unittest discover -s tools/voice_quality -p "test_*.py"
Push-Location AutoVoiceServer
try {
    $env:VOICE_QUALITY_LOAD = '1'
    .\gradlew.bat :telemetry:test --tests "*QualityLoadTest" --rerun-tasks
} finally {
    Remove-Item Env:VOICE_QUALITY_LOAD -ErrorAction SilentlyContinue
    Pop-Location
}
$g1 = 'AutoVoiceServer/telemetry/build/quality/g1'
python -B tools/voice_quality/audit.py --db "$g1/backup.db" --export "$g1"
```

QualityLoadTest 在 127.0.0.1 随机端口创建临时 Spring 服务、独立令牌和空 SQLite 库。仅用这条命令运行写入脚本。全程使用合成 ID。脚本先通过 /round 和 /events 回放 g1.json，再按 7 天窗口预置 1 万轮。两个读者并发查询，另一个线程以每秒 5 包写入。退出码非零时先查 build/quality/run.log，检查读写预算和对账差异。常规测试跳过此项，避免 CI 的共享资源影响耗时。

audit.py 以只读模式打开一致性备份。输入目录包含 summary.json（原始接口响应）和 ids.json（筛选键到所有页轮次 ID 数组的映射）。至少提供 all、abnormal=true。还支持 primary、arbiter、execution、playback、spanState 的单条件集合。采集期间冻结写入，使用同一 snapshot，发生 409 就重新导出。比对重复 ID、遗漏、分位数和状态计数，均值允许误差 0.01 毫秒。退出码 0 表示一致，1 表示存在差异，2 表示输入不完整或不可读。不要提交真实数据、令牌、录音或数据库。

压测库只对账汇总和写入 ID 清单。G1 另对账 26 个列表集合。详见[验收记录](../../docs/qa/voice-quality-acceptance.md)。
