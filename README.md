# ComputerCraft: Codex（CC:C）

在 CraftOS 开机终端直接输入：

```text
@防御龙，帮我写一个仓库看板，把箱子里数量最多的五种物品显示在旁边的监视器上
```

助手会在**这台电脑**上查看外设、写 Lua、运行检查，再告诉你怎么启动程序。工具执行出错时，错误会交回模型，它可以继续修改。下一句可以接着说：

```text
@防御龙，把数量改成右对齐
```

终端显示当前动作和回复；按住 **Ctrl+T** 取消。输入 `agent --reset` 开始新对话。每台开机电脑各自保留对话，重启电脑后从新对话开始。

## 安装和登录

1. 使用 **Minecraft 1.21.1、NeoForge 21.1.266、CC:Tweaked 1.121.0**。把 `cc-c-0.1.0.jar` 放进服务端的 `mods/`（单人游戏放进实例的 `mods/`）。要在 CC 屏幕上输入、显示中文，安装适配当前 CC 版本的 Unicode 支持模组；纯英文终端可以改用 `@dragon` 和英文提示词。
2. 在**运行游戏服务端的机器**安装 [OpenAI Codex CLI](https://developers.openai.com/codex/cli/)。本项目对接的是 0.169.0 的 app-server 协议。确保启动 Minecraft 的用户能在 PATH 中找到原生 `codex` / `codex.exe`。Windows 若只有 npm 的 `codex.cmd`，将环境变量 `CCAGENT_CODEX` 指向原生 `codex.exe` 的绝对路径，再启动游戏。
3. 管理员在 Minecraft 中输入 **`/ccc login`**，打开返回的官方验证页面，输入设备码，选择 **Sign in with ChatGPT**。出现“ChatGPT 已登录”后即可在 CC 终端使用，无需 API key。账号需有 Codex 访问权；如果账号策略关闭了设备码登录，参见 [OpenAI 的设备授权说明](https://developers.openai.com/codex/auth#device-code)。

登录由[官方 Codex app-server](https://developers.openai.com/codex/app-server)管理。游戏目录下的 `cc-c-runtime/` 保存本实例的登录和会话，不要随整合包分发。所有能操作游戏电脑的玩家共用该账号的 Codex 用量；任务中读出的文件、外设结果和共享笔记会作为上下文发给模型。

如果服主能在服务器本机打开浏览器，也可以在游戏目录用同一系统用户完成官方浏览器登录。例如在 PowerShell 中运行：

```powershell
$env:CODEX_HOME = Join-Path $PWD 'cc-c-runtime'
codex login
```

## 全服设置

这些是 Minecraft 管理员命令。CC 电脑不需要单独配置：

| 命令 | 作用 |
| --- | --- |
| `/ccc` | 查看当前触发词、模型、推理强度 |
| `/ccc trigger @小龙` | 立即改用 `@小龙，……`，已开机的终端也生效 |
| `/ccc models` | 列出登录账号可用的模型 ID |
| `/ccc model <模型ID>` | 从下一次请求起使用该模型及其默认推理强度 |
| `/ccc effort high` | 切换推理强度；可选值取决于当前模型 |
| `/ccc model default`、`/ccc effort default` | 恢复账号默认模型或当前模型的默认推理强度 |

触发词按字面匹配，后面可接中文逗号、英文逗号或空格。想在未运行开机脚本的子 shell 中调用，直接用 `agent 帮我列出外设`。

## 提示词、技能和共享记忆

第一次启动服务端后，打开游戏目录中的 **`config/cc-c/`**。这些文件使用 UTF-8，修改后从下一次请求起生效。

- **`prompt.md`**：写所有电脑都要遵守的约定，例如“监视器默认使用黑底白字，程序提供单帧预览”。
- **`skills/<技能名>/SKILL.md`**：每个目录放一个技能。模型先看到技能目录名，遇到相符任务再按需读正文，也能读取正文引用的目录内文本文件。自带的 `skills/monitor/SKILL.md` 是可直接修改的显示器示例。
- **`memory.md`**：所有电脑共享的长期笔记。对一台电脑说“全局记住：我们把铁锭缓冲箱叫作铁库”，其他电脑的下一次请求就能读到。要纠正或遗忘一条记忆，直接改或删对应行。

## 构建

使用 JDK 21，运行 `./gradlew build`（Windows：`gradlew.bat build`）。模组位于 `build/libs/cc-c-0.1.0.jar`。测试启动无头 CC:Tweaked 和原版 CraftOS，用固定的模型协议应答检查终端呼叫、实际 Lua 文件读写、工具错误回传和跨轮续接，不消耗账号额度。
