---
name: autovoice-workspaces
description: 在 AutoVoice 开发、独立评审、交接或收尾时使用。检查任务归属，创建或复用 Git 工作树，归档可同步的评审、架构验收和交付记录，安全回收已结束的任务目录。
---

# AutoVoice 跨 Agent 工作区

从仓库根目录读取 [共同约定](../../../AGENTS.md) 和 [分支流程](../../../docs/development-workflow.md)。本文件可直接阅读，无需访问任何 Agent 的私有目录。以下命令在任一 AutoVoice 工作树根目录执行。使用 Git 2.31+、Python 3.10+ 标准库，macOS 将 `python` 换为 `python3`。

## 开工与续做

1. 核对任务编号、负责人、仓库来源和分支。协调者在现有任务看板登记负责人、分支、目标和验收条件。看板若只保存在本机，跨机交接时通过 PR 记录已推送分支、完整 SHA、状态及未完成事项。
2. 运行 `python tools/workspace.py list` 和 `git status -sb`。已有任务复用原工作树，先与负责人确认，避免并发写入。换机器时先确认原机器已提交并推送，再 fetch 并检出该任务的远端分支。未推送的文件不会随 Git 同步。
3. 新任务使用下例。替换 Agent、任务号和用途，使用小写字母、数字及连字符。每项任务独立分支，评审使用独立的 review 任务。脚本从最新 origin/dev 建分支，目标位于**主克隆同级**的 `AutoVoice-worktrees/<agent>-<任务号>-<用途>`。不要在主目录、SDK、仓库内部或其他 Agent 的私有目录手建副本。工具已分配的隔离工作树和在途任务保留原位。

```sh
python tools/workspace.py create claude-263-engine --branch claude/263-engine
```

首次跨机交接前，注意 `create` 使用 `--no-track`，新分支没有上游。交出方先确认当前分支和待交接提交。仅在获准推送后，执行以下命令，将上游设为同名远端任务分支，核对并记录分支名、本地和远端的完整 SHA。两者不一致时暂停交接。

```sh
git push -u origin claude/263-engine
git rev-parse HEAD
git ls-remote --exit-code origin refs/heads/claude/263-engine
```

接手方先在另一台电脑的主克隆检查工作树列表和本地分支。`git fetch origin` 后，用 `git rev-parse origin/claude/263-engine` 核对交接记录中的完整 SHA，一致后再续做。仅在本地还没有该任务分支时执行下面的示例。已有本地分支时，确认分支状态后在原工作树续做，或在未被检出时使用 `git worktree add <目录> <本地分支>`。

```sh
git worktree add --track -b claude/263-engine ../AutoVoice-worktrees/claude-263-engine origin/claude/263-engine
```

进入任务工作树。新克隆先按 AGENTS.md 安装钩子。按仓库要求验证、提交，并以 PR 合回 dev。脚本不会推送或创建 PR。

## 归档与换机

- [评审](../../../docs/reviews/README.md) 记录版本、问题、证据、影响及未验证项。[架构验收](../../../docs/architecture/README.md) 对照原计划列出每项目标、结果、例外及遗留问题。[交付](../../../docs/deliveries/README.md) 区分合并、CI、部署、设备验证和回退依据。文件名用 `pr-<编号>.md`，跨主题用相对链接引用，更新对应索引。
- 仅提交脱敏正文、可复现命令和可跨设备访问的链接。原始日志、构建产物、临时探针留在主克隆同级 `AutoVoice-archives/<任务号>/`。密钥和个人数据不得入库。需要共享的大包经授权上传到受控存储或 GitHub Release，在文档附权限范围、链接和 SHA-256。
- 文档随功能分支提交或走独立文档 PR。合入后其他电脑在干净的主克隆执行 `git switch dev` 和 `git pull --ff-only origin dev`。有在途任务时另开工作树，禁止强制重置。仅同步 Git 跟踪的文件。

## 收尾

获准清理后，先向负责人确认任务已结束，检查会话、终端、构建进程和任务看板。核对历史与报告归档，保留有疑问的目录。

在目标工作树运行 `git status --ignored` 和 `git ls-files -v`。后者的小写标记表示 `assume-unchanged`，`S` 表示 `skip-worktree`，`s` 表示两者同时存在。这些标记可能隐藏本地编辑，即使状态为空，脚本也会拒绝清理。保留工作树和索引，请负责人核对并备份本地文件。不要为通过检查自动取消标记、重写索引或覆盖文件。

确认无疑后退出目标目录，从主克隆执行以下命令。

```sh
python tools/workspace.py remove claude-263-engine --inactive
```

`--inactive` 表示已人工确认空闲，脚本不探测其他 Agent 的会话。仅清理明确点名、已合入 origin/dev 且干净的公共工作树。锁定、存在本地文件、孤立历史或合并证据不足时停止，检查原因，不使用强制删除。保留分支与提交，复查工作树列表并记录结果。
