# 教程 25-Agent工程工具实战：Agent 工程工具实战 — 02-权限模型与 settings 分层

> **定位**：权限配置决定 Agent 的"活动半径"——太松它半夜删你分支，太紧它一步一问把你变成人肉审批机。本篇讲：权限模式怎么选、settings 的分层优先级、allow/ask 规则的实战写法、以及本仓验证过的禁区实践。这是"划得清"的一篇：配好之后 Agent 又快又稳，配不好两个方向都是灾难。
>
> **口径**：settings 结构与权限模式为通用稳定面；具体字段名随版本演进，落地时以 `/permissions` 面板和官方文档核对。


## 1. 权限模式：三种姿态，按信任度切换

| 模式 | 行为 | 适用 |
|------|------|------|
| 默认（default/ask） | 每类敏感操作首次询问，可选"本次会话不再问" | 不熟悉的仓、生产环境、初次合作 |
| acceptEdits | 自动接受文件编辑，命令仍询问 | 信任度建立后的日常开发（主流工作档） |
| bypassPermissions（YOLO） | 全部放行 | **仅限**：一次性脚本仓、容器/VM 内、可整体丢弃的环境 |

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：官方 `--permission-mode` 全集为 `default`/`acceptEdits`/`plan`/`auto`/`dontAsk`/`bypassPermissions`（[CLI 参考](https://code.claude.com/docs/en/cli-reference)），本表取工程常用三档展开、plan mode 见心得二。一个官方细节：`permissions.defaultMode` 设为 `auto`/`bypassPermissions` **只在用户层及以上生效**，项目层与本地层写了不生效（[settings 文档](https://code.claude.com/docs/en/settings)）——「bypass 只给可丢弃环境」在配置层同样是硬约束。

**心得一：模式是动态的，不是站队**。成熟工作流是在仓内用 acceptEdits 起步，任务涉及危险操作（改 CI、动依赖、碰数据）时临时降档或切 plan mode 先审计划。全程 default 的人效率低，全程 bypass 的人在等一次代价高昂的信任教训。

**心得二：plan mode 是"第五种权限"**。Shift+Tab 切入的 plan mode 本质是"只读 + 审批门"：Agent 可以探索（读文件、跑只读命令）但动手前必须过你这一关。大改、批量整改、架构变更，先进 plan mode 拿方案——批准的就是终态蓝图，执行阶段你只需要看 diff。

## 2. settings 分层：优先级与分工

配置文件四层（高→低优先级）：

```text
企业管理策略（managed settings）        # 组织强制，个人改不了
  ↓ 命令行参数                          # 一次性的临时覆盖
  ↓ .claude/settings.local.json        # 项目内个人（不提交）
  ↓ .claude/settings.json              # 项目内团队（随 git 提交）
  ↓ ~/.claude/settings.json            # 用户全局
```

> **规格来源**（code.claude.com 官方文档，2026-09-30 核对）：上方优先级序列与官方逐层一致（[settings 文档](https://code.claude.com/docs/en/settings)）。两条官方现行行为补充：① `settings.local.json` 由 Claude Code **首次代写时自动加入全局 git excludes**，手工创建的才需要自己进 `.gitignore`——本节「必须加进 .gitignore」是对两类来源都安全的保守口径；② 同一列表键（如 `permissions.allow`）跨层是**合并不是覆盖**——团队层与个人层的 allow 规则会同时生效。

**分工纪律（踩坑沉淀）**：
- **团队层（settings.json）放共性**：本仓通用 allow 规则、项目级 hooks——随 git 走，全组一致；
- **个人层（settings.local.json）放私有**：本机路径差异、个人 MCP 服务器、个人环境变量——**必须加进 .gitignore**，否则一次 commit 泄露私有配置；
- **全局层只放真正的个人通用项**（主题、全局 allow 的只读命令类）——全局放项目相关规则是新手最常见的分层错误，会在别的仓里莫名其妙放行/拦截。

## 3. allow/ask 规则的实战写法

规则格式按"工具:匹配模式"组织，实战中值得预先放行的（省下大量确认点击）：

```json
// .claude/settings.json（团队层，节选示意——字段以 /permissions 面板生成的为准）
{
  "permissions": {
    "allow": [
      "Bash(git diff:*)",        // 只读 git：放行，看 diff 不该被打断
      "Bash(git log:*)",
      "Bash(mvn -q compile:*)",  // 编译验证：高频且无破坏性
      "Read(~/.zshrc)"           // 明确需要的个人配置读取
    ],
    "deny": [
      "Read(.env)",              // 密钥文件：连读都不许
      "Bash(git push:*)"         // 推送必须人工：外发动作最危险
    ]
  }
}
```

> **⚠ 来源核对**（code.claude.com 官方文档，2026-09-30）：官方明确 **settings 文件是严格 JSON——`//` 注释与尾逗号都是语法错误**，下次启动会报 Settings Error（[settings 文档](https://code.claude.com/docs/en/settings)）。上例 `//` 注释仅为讲解示意，**落盘时必须去掉**。规则语法本身与官方一致：`工具(匹配模式)`，`Bash(git diff:*)` 的 `:*` 是结尾通配的官方等价写法；「deny 优先于 allow」亦为官方明文——allow 规则无法在 deny 规则中豁免出例外（[权限文档](https://code.claude.com/docs/en/permissions)）。

**三条判断准则**（什么该 allow 什么该 deny）：
1. **只读默认松，外发/删除默认紧**——读文件、编译、跑测试放行；push、rm、改 CI、装依赖必须过人；
2. **deny 优先于 allow，且用于"绝对红线"**——密钥文件、生产配置；普通"不希望它做"的事用 CLAUDE.md 规则表达（软约束）而不是 deny（硬拦截），两套机制别混用；
3. **询问弹窗时选"不再询问"要克制**——它写的是持久规则，顺手一点就把临时豁免变成了永久放行，定期 `/permissions` 审一遍清理。

## 4. 与 CLAUDE.md 禁区的配合（本仓实例）

权限系统管"能不能"，CLAUDE.md 管"该不该"，两者互补。本仓实例：src/ 下源码**绝对禁止修改**是写在 CLAUDE.md 里的（Agent 层自我约束），配合 git diff 人工复核兜底；而 `.env`、`.gitignore` 不可改这类"违反即事故"的，同时写进规则并考虑 deny 硬拦。**层级对应**：事故级 → deny 硬拦；质量级 → CLAUDE.md 规则；口味级 → 不配置，口头迭代。

## 5. 一次权限事故复盘（为什么分层不可省）

真实场景还原：某开发者图省事，把含本机私有 MCP 配置（带内网服务地址）的 settings 文件提交进了团队层——同事拉取后 Agent 自动连不上还反复重试，且内网地址暴露给了外包协作者。事故链条三环：分层混淆（私有进了团队层）、.gitignore 未覆盖、提交前未审 diff。**三道防线对应拆解**：local 文件永远 gitignore、团队层提交前人审、全局层只放无项目语义的项。权限分层的本质不是功能分类，是**泄露半径控制**——每一层的每一项配置，提交前问一句"这一层被谁看到都无害吗"。

## 6. 心得清单

1. **审批弹窗不是干扰，是训练信号**——每次点"允许/拒绝"都在定义这个仓的边界，随手点等于放弃治理；
2. **信任建立是渐进的**：新仓 default 跑两天 → 观察 diff 质量 → 升 acceptEdits → 危险操作始终人工；
3. **CI/自动化环境里才考虑 bypass**，且容器化隔离优先于裸机 bypass（04 篇展开）；
4. **定期审计三处**：`/permissions` 面板、settings.local.json 是否被误提交、CLAUDE.md 禁区是否还符合当前项目阶段。

## 6. 总结

- 模式按信任度动态切：default → acceptEdits → 危险操作降档/plan mode；bypass 只给可丢弃环境；
- settings 四层各管一段，团队共性随 git、个人私有进 local（并进 .gitignore）、全局层保持纯净；
- 规则写法三准则：只读松外发紧、deny 只给红线、持久豁免要克制；与 CLAUDE.md 的分工 = 硬拦事故、软管质量。

### 合上书自测

1. settings 四层加企业策略的优先级顺序是什么？`settings.local.json` 的 gitignore 现行官方行为是「谁写谁负责」——怎么理解？
2. 三档权限模式加 plan mode 各自适用什么场景？`defaultMode` 设为 `bypassPermissions` 在项目层生效吗（官方细节）？
3. allow/deny 三准则是什么？「事故级 → deny 硬拦、质量级 → CLAUDE.md 规则、口味级 → 不配置」各举一例。
4. 权限事故复盘的三环链条与三道防线分别是什么？分层配置的本质是在控制什么？
5. 审批弹窗点「不再询问」把规则写到了哪一层？为什么点了之后要定期 `/permissions` 审一遍？

下一步：03 篇讲扩展层——MCP、skills、子代理与 hooks 自动化。
