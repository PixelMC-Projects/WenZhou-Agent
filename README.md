<p align="center">
  <img src="docs/logo.png" width="180" alt="问舟 AI">
</p>

<h1 align="center">WenZhou AI · 问舟</h1>

<p align="center">
  面向 <strong>Minecraft 1.20.1（Forge）</strong> 的游戏内整合包 AI 助手——实时查服、知识图谱加速、右键指物提问、直出 3×3 配方卡与公屏分享。
</p>

<p align="center">
  <strong>简体中文</strong> ·
  <a href="README.en.md">English</a> ·
  <a href="https://github.com/PixelMC-Projects/WenZhou-Agent/issues">反馈问题</a> ·
  <a href="LICENSE">Apache-2.0</a>
</p>

---

玩大型整合包最头疼的，就是攻略过期、魔改配方查不到，或者通用 AI 凭空胡编。**问舟 AI（`wenzhouai`）** 直接集成在 **旅人手册（PixelMC-Hub）** 中，结合整合包离线知识图谱与服务端实时核验，让你不用切出游戏就能查到当前服务器真正生效的做法。

## 核心特性

| 特性 | 说明 |
| --- | --- |
| **真查服 + 知识图谱加速** | 结合整合包知识图谱与服务端实时检索，核对真实生效的工作台与机器配方、战利品表、世界生成、村民/游商交易及魔改脚本，告别瞎编云攻略。 |
| **3×3 配方卡与物品悬浮提示** | 流式输出回答，正文内嵌真实游戏物品图标（悬停可看原版提示）与核实过的可视化 3×3 合成图卡片。 |
| **右键指方块 & 拼音搜物品提问** | 点击「选择世界方块」回到世界右键任意方块即可带入提问；也支持直接拼音搜索整合包物品或快捷发起追问。 |
| **结合你的个人进度作答** | 实时读取提问者当前的 FTB 任务前置与进度、SDM 商店价格与库存、食物手册进度，给出贴合当前阶段的建议。 |
| **一键分享问答到公屏** | 查到好攻略可一键分享到服务器聊天栏，同服好友点击链接即可直接查看完整回答与配方卡片。 |
| **多模型切换与透明额度管理** | 支持服主配置多种模型与推理档位、玩家准入白名单、配额限额与历史会话审计；玩家侧可实时查看排查步骤与当次费用。 |

## 安装与使用

客户端与服务端均需安装（Minecraft `1.20.1` · Forge `47.3.33+`）。

- **前置依赖**：双端安装 [PixelMC-Hub](https://github.com/PixelMC-Projects/PixelMC-Hub)，服务端安装 [PixelMC Manager](https://github.com/PixelMC-Projects/pixelmcmanager-forge)。
- **服主配置**：在 Manager 网页后台配置模型接口、知识库与玩家准入权限。
- **玩家使用**：游戏内按 **`H`** 打开旅人手册，点击左侧「问舟」即可开始提问。

## 进阶文档

- [部署与回滚指南](DEPLOYMENT.md) · [Manager 网页后台配置说明](ADMIN-WEB.md) · [开源致谢](NOTICE.md)

---

<p align="center">
  原作者：<a href="https://github.com/PixelMC-Projects">zcpu · PixelMC</a> · 基于 <a href="LICENSE">Apache-2.0</a> 协议开源
</p>
