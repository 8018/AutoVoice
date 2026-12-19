# F04 证据判定

- `device-red.txt`、`recommended-red.json`、`second-red.json` 是早期“标志清零后可重新规划”的探针，证明本地标志与适配器状态不同。该预期不满足 F04-B01，不计功能验收。
- `device-green.txt` 与 `flag-probe-*-not-acceptance.json` 对应曾临时使用 started 标志推导 Stopped 的实现。虽探针通过，该实现违反既定边界，已撤回，不计通过。
- `timeout-red.txt` 才是本批正确失败证据：真实 Android Runtime 无结束回执时等待超过 15 秒，没有有界超时。
- `device-final.txt`、`recommended-final.json`、`second-final.json`、`runtime-final.json` 对应最终实现。真实 SDK 只验证启动与停止未知边界；可信 Stopped 由运行时受控夹具注入，不能替代高德正常结束验收。
- `build-identity.json` 记录最终目标及测试 APK 身份。真人、驾驶均未运行。F04 正常能力仍 blocked_no_trusted_vendor_receipt。
