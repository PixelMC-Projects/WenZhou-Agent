<p align="center">
  <img src="docs/logo.png" width="180" alt="WenZhou AI">
</p>

<h1 align="center">WenZhou AI · 问舟</h1>

<p align="center">
  An in-game modpack AI assistant for <strong>Minecraft 1.20.1 (Forge)</strong> — live server verification, knowledge graph lookup, world block picking, 3×3 recipe cards, and one-click chat sharing.
</p>

<p align="center">
  <a href="README.md">简体中文</a> ·
  <strong>English</strong> ·
  <a href="https://github.com/PixelMC-Projects/WenZhou-Agent/issues">Issues</a> ·
  <a href="LICENSE">Apache-2.0</a>
</p>

---

In heavily customized modpacks, external wikis are often outdated and generic AI tools hallucinate nonexistent recipes. **WenZhou AI (`wenzhouai`)** lives inside **PixelMC-Hub**, combining a modpack knowledge graph with live server inspection to deliver verified, in-game answers.

## Features

| Feature | Description |
| --- | --- |
| **Live Server Verification + Knowledge Graph** | Inspects your server's actual crafting and machine recipes, loot tables, worldgen, villager trades, and scripts so answers match your real modpack. |
| **3×3 Recipe Cards & Real Item Tooltips** | Streams rich replies with live Minecraft item icons (with native hover tooltips) and verified visual 3×3 crafting grids. |
| **Pick World Blocks & Quick Item Search** | Click the world picker and right-click any block in front of you to ask about it directly, or insert modpack items via built-in search (with Pinyin support). |
| **Player-Aware Answers** | Reads the asking player's FTB Quests progress, SDM Shop availability/prices, and food collection progress for tailored guidance. |
| **Share Answers in Server Chat** | Share a verified answer to public chat with one click so teammates can open the full reply and recipe cards right away. |
| **Multi-Model & Quota Controls** | Admins manage model providers, reasoning tiers, player allowlists, quotas, and history in Manager; players see live lookup steps and transparent session costs. |

## Installation & Usage

Install on **both client and server** (Minecraft `1.20.1` · Forge `47.3.33+`).

- **Dependencies**: [PixelMC-Hub](https://github.com/PixelMC-Projects/PixelMC-Hub) on both sides, and [PixelMC Manager](https://github.com/PixelMC-Projects/pixelmcmanager-forge) on the server.
- **Admin Setup**: Configure model credentials, knowledge settings, and player access in the PixelMC Manager web console.
- **In-Game Usage**: Press **`H`** to open the Traveler's Handbook and open **WenZhou** from the sidebar.

## Further Reading

- [Deployment & Rollback Guide](DEPLOYMENT.md) · [Manager Web Setup](ADMIN-WEB.md) · [Third-Party Notices](NOTICE.md)

---

<p align="center">
  Created by <a href="https://github.com/PixelMC-Projects">zcpu · PixelMC</a> · Licensed under <a href="LICENSE">Apache-2.0</a>
</p>
