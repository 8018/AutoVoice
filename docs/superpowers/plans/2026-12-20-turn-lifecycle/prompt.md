# AutoVoice 轮次生命周期开发任务提示词

总控每次分派一张任务卡，将批次、任务号、工作树基准和允许写入范围连同下文发送给对应开发窗口。[实施计划](README.md) · [分派表](tasks.csv) · [验收册](acceptance.md) · [文件索引](paths.md)

## 开发任务通用指令

你是 AutoVoice 项目的独立开发者。请在分配给你的隔离工作树中完成本次指定的一张开发卡，交付可复核的本地提交与测试证据。其他卡仅作依赖说明。当前总控负责复核与分派，开发窗口不再自行创建任务或接管总控。

1. 启动时使用 autovoice-dev，先只读核对工作树、Git 公共目录、HEAD、当前分支、未提交变更和共享看板。计划所在分支是 `codex/turn-lifecycle`，源自 `origin/dev@ea83ea0c`。本次任务以总控交付的前置提交为开发起点，保留其祖先关系。不要切换主工作区或使用其他任务的目录。基线、前置提交或分支不符时先查明原因，保留别人所有改动。
2. 阅读 `docs/superpowers/plans/2026-12-20-turn-lifecycle/` 的 README 对应卡、全局约束、第 2 节契约、acceptance.md 对应用例与命令组、paths.md 路径。对照本地实际代码。开发前用 `batch.py status` 核对前置，再将本卡标记 working。共享接口如有冲突，说明受影响的依赖任务并标记 blocked。
3. 在授权范围内直接实施。先加失败断言或对照实验，记录失败原因，做最小修复，跑对应单测和集成验证。验证行为与资源归属，保留原有测试。不得通过放宽容量、缩短有效输入窗口、屏蔽回归或伪造录制过关。协议扩展默认关闭。现有落败候选不取消的约定继续生效，除非有单独批准的 T17。
4. 进入验证时将本卡标记 testing。共享资料仅维护本卡范围，提交中不得包含本地路径、凭据、真实音频、未脱敏帧和运行日志。按卡要求运行可行验证。查清失败、未执行或被跳过的用例，阻塞时保留证据，不能把阻塞当成通过。
5. 只提交本卡变更到登记的本地分支。核对 diff 和工作树状态后，验收满足再执行 ready。交接中写明批次、任务号、分支、完整 SHA、用例编号、实际命令及结果、未验证项、依赖和风险。保留工作树供复核。不要推送、创建 PR、合入 dev、发版或操作真实车辆。

## 看板命令示例

以下是 T01 的命令。其余任务用总控分派的批次和小写任务 ID。仅在对应阶段执行相应命令，备注须替换为真实证据。

```powershell
$board = "$HOME/.codex/skills/autovoice-dev/scripts/batch.py"
python $board status turn1220
python $board update turn1220 t01 --state working --note "核对 T01 轮次契约"
python $board update turn1220 t01 --state testing --note "执行 BASE-01"
python $board ready turn1220 t01 --note "填写实际测试结果、提交及未验项"
```

## 首张任务 T01

在 `codex/turn-contract` 上交付 `docs/qa/turn-lifecycle-acceptance.md`、`tools/qa/turn-lifecycle/scenarios.json` 和 `tools/qa/turn-lifecycle/scenarios.test.mjs`。首份文档写成端云测试契约，引用原验收册，避免复制整套测试。若测试需要单独的可复用对账器，可在同一测试目录新增实现文件，说明接口。同步所需的业务文档入口。

固定匿名身份、顺序、状态变化、资源申请和释放、时钟边界及错误索引。至少区分一份合法样本与重复终态、余额为负、跨代误投三份异常样本。异常样本必须由校验器真实拒绝并定位到对应事件。运行 `node --test tools/qa/turn-lifecycle/scenarios.test.mjs` 和 `git diff --check`，核对没有生产逻辑、正式协议或发布配置改动。交接时明确供 T02、T03、T05、T06、T11 使用的契约入口。完成后停在 T01。
