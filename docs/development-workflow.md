# 分支与发布流程(dev 工作流)

原流程基线为 2026-09-11。当前说明不代表远端配置已切换。

## 流程总览

新建或复用任务工作树、换机交接与回收见[跨 Agent 工作区技能](../.agents/skills/autovoice-workspaces/SKILL.md)。Windows 与 macOS 各自创建工作树，通过 Git 同步代码及[评审、架构验收和交付记录](README.md)。

```
codex/feature-* ──PR──▶ dev ──(发布 train PR)──▶ main ──自动部署──▶ 生产(8080)
                          │
                          └── 验收后发布邀请制 dev 栈（8090/8092/8093）
```

1. **日常开发**:feature 分支(`codex/*`)→ PR 目标 `dev` → CI 全绿 → 合并。
   服务端从验收过的 dev 提交构建。纯客户端变更验证 debug APK，无需重启服务。
2. **发布**:一批功能在 dev 验证稳定后,从 `dev` 提一个 PR 到 `main`(发布 train)。
   合并后走既有生产自动部署,流程不变。
3. **hotfix**:紧急修复直接 `codex/fix-*` → PR 到 `main`;合并后立即以
   "main → dev 同步" PR 带回 dev,避免漂移。

## 分支保护

- `main` / `dev` 均要求 PR 合并。原有六项必过检查包括 Schema、Classic、Omni、Android 汇总和两个 Web。
- `dev` 额外要求架构守护、网关协议一致性和导航回放三项检查。保留严格更新要求。
- 工作区脚本的回归测试在本地按需运行，CI 不再调度 Windows 和 macOS 工作区任务。修改工作区脚本后，可在 Windows 运行 `python -B tools/test-workspace.py -v`，在 macOS 运行 `python3 -B tools/test-workspace.py -v`。测试只操作临时仓库。
- 为兼容分支保护，`Android tests, lint and build` 沿用原检查名，同时核对路径检测和上述三项的执行结果。单独改动 Android 也要从双后端重新采集网关帧，执行协议检查和导航回放。纯文档改动允许按路径跳过。缺少路径标记、检查失败、取消或应跑未跑均阻止合并。
- 架构守护以目标分支为基线比较依赖许可。新增模块或扩权须先单独评审。不要在功能改动中删除禁用组、移除消费者约束或扩大依赖白名单。
- 必过的 Android 汇总作业始终执行基线自测。CI 从目标提交取出 `tools/guard-baseline.py`、测试与夹具，在临时目录校验候选守护。首次引入时，仅对旧 dev `691b00a1`、`d77e5c5c` 和旧 main `87987096` 使用校验摘要固定的引导脚本与 dev 原始测试，补齐 R15 所需模块图夹具。后续缺少脚本、测试或基线时失败。
- 检查 CI 作业摘要中列出的守护文件、依赖许可、行数例外与契约预算差异。CODEOWNERS 用于指定评审责任人。当前仅一名可写维护者，尚未强制独立人工批准。具备第二名合格维护者后，应对守护改动启用独立审批。仓库内工作流本身仍可被 PR 修改。
- 两个后端分别执行完整 check、三个 bootJar 和 75% 行覆盖率检查。目录模式要求与模块图一一对应，Android 按原门槛逐组指定报告。Node 覆盖率入口调用 Python 3 标准库解析 XML。
- 本地回放使用两个后端本次生成的原始帧。设置 `NAV_REPLAY_DIR` 和 `NAV_REPLAY_COMMIT` 后执行 `node tools/run-navigation-replay.mjs <新证据目录>`，Iflytek 和 Open 的 Debug、Release 各自核验全部 82 项。
- 不允许直接 push 到 `main` 或 `dev`。

## dev 栈

dev 使用独立云服务器 `8.153.153.77`，生产继续使用 `47.94.4.204`，两套部署栈在
主机、进程、目录和数据层面完全隔离:

| | 生产 | dev |
|---|---|---|
| 端口 | 8080 / 8082 / 8083 | 8090 / 8092 / 8093 |
| systemd | autovoice-gateway / tts / skill-manager | av-invite-gateway / av-invite-tts / av-invite-skills |
| 目录 | /opt/autovoice/ | /opt/av-invite/ |
| 配置 | /etc/autovoice/.env | /etc/av-invite/ |
| 数据 | 生产路径 | /var/lib/av-invite/ |

邀请制网关的 `autovoice.skill-manager.url` 必须是 `http://127.0.0.1:8093`。保留每个进程的独立配置。详见[部署、健康检查和回滚](../AutoVoiceServer/deploy/README.md#dev-邀请制服务)。

## CI 与部署触发

- CI 在 `push: main/dev` 和所有 PR 上运行,检查内容相同。
- 生产:CI(main)成功 + `AUTO_DEPLOY_PRODUCTION=true` → 自动部署。
- dev 默认采用本机直发。首次切换前将仓库级 AUTO_DEPLOY_DEV 设为 false 并回读，确认没有在途发布。设置为 true 后，dev 推送的 CI 成功会触发邀请制服务更新，不能并行执行两条路径。
- 两者都可手动触发(Deploy production / Deploy dev),互不影响。

## Android 连 dev

邀请制客户端使用 HTTPS/WSS 和设备票据，见[邀请制 Android 说明](invite/android.md)。下述直连配置仅供旧版隔离环境参考，不适用于邀请制主机。

构建期即绑定环境:本地 `debug` APK 默认加载 `demo-dev.json`,连接
`ws://8.153.153.77:8090/ws`;CI 对 dev 分支及目标为 dev 的 PR 同样固定为 dev，
main 验收构建固定为生产。`release` APK 无条件加载 `demo-full.json`,连接生产。
手机设置区只保留“在线 / 离线”功能模式,不提供 dev/生产服务器切换入口。

配置资产不保存接入令牌；当前 dev 验收环境已启用网关鉴权。开发机在
`AutoVoice/local.properties` 配置
`gateway.authToken=<token>`；CI/发行构建通过 `AUTOVOICE_GATEWAY_AUTH_TOKEN` 注入。
dev 与生产使用不同令牌时，由各自构建环境提供，手机端不可切换。

## TLS 与明文策略(D03c)

- Android **debug 构建**保留明文流量例外(局域网/dev 栈 `ws://` 联调);
  **release 构建禁用非必要明文**,生产网关地址必须 `wss://`。
- 服务端生产 TLS 两种方式:反向代理终结(推荐)或网关直连(application-production.yml
  的 `server.ssl.*` 占位),见 `AutoVoiceServer/deploy/README.md`。
- CI 校验 release 合并 manifest 必须 `usesCleartextTraffic="false"`。

## 关联设计与适用范围

开发分支从 dev 切出，PR 目标为 dev。总控按批次核对每项提交和验收证据，确认制品版本后再发布。生产沿用 dev 到 main 的发布流程。紧急修复同步回 dev。分支合并、服务部署、设备安装分别留证。

来源：[Dev 分支工作流与 dev 云环境设计(2026-09-11)](99-archive/sources/superpowers/specs/2026-09-11-dev-branch-workflow-design.md)
