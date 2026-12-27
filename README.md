<p align="center">
  <img src="assets/icon.png" width="96" height="96" alt="HeyboxAI" />
</p>

<h1 align="center">HeyboxAI</h1>

<p align="center">
  小黑盒帖子 AI 总结与对话模块（LSPosed / libxposed API 102）
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="GPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Xposed-LSPosed%20%2F%20API%20102-black.svg" alt="LSPosed API 102" />
</p>

## 功能一览

| 模块 | 说明 |
| --- | --- |
| **原生双入口** | 帖子页右上角注入 `AI` 胶囊按钮（跟随深浅色主题、兼容分屏小窗、长按临时隐藏）；小黑盒「通用设置」中直达模块设置页 |
| **深度内容提取** | 结合网络嗅探与静默分页抓取主楼正文、外链网页正文、后续楼层与折叠楼中楼，自动跟随当前排序（热门 / 正序 / 倒序）与只看楼主状态 |
| **上下文与水楼过滤** | 支持「仅看主楼 / 前 5 / 10 / 20 / 50 / 100 楼 / 全帖讨论」多档位切换；默认开启水楼过滤（可关闭），过滤纯插眼/打卡并保留高赞、附图与楼主发言 |
| **流式与推理体验** | 平滑打字机流式输出、随时零延迟停止与重新生成；支持折叠展示推理模型思考过程（`reasoning_content` / `<think>`）并显示真实 Token 用量 |
| **主楼看图（可选）** | 默认关闭，按需开启后首轮自动附带主楼图片（最多 4 张）；若模型不支持视觉输入会自动降级为纯文本重试 |
| **多服务商与自定义** | 内置常见服务商预设与多中转站管理，支持拉取模型列表与流式首字测速；支持自定义快捷提问词与系统提示词 |
| **本地会话管理** | 对话记录自动原子落盘保存在本地，支持全屏浏览历史详情、跳转回原帖并自动唤起 AI 对话、单独或批量清理 |

## 安装与使用

1. 下载并安装 APK（无桌面图标），在 **LSPosed** 中启用模块并勾选「小黑盒」，强行停止后重启小黑盒。
2. 进入任意帖子点击右上角 **AI** 按钮，或前往小黑盒「我的 → 设置 → 通用设置 → HeyboxAI 设置」。
3. 在「供应商」中添加服务商并填写 API Key，拉取或选择模型即可开始总结与追问。

> 接口兼容标准 OpenAI 格式（`/v1/chat/completions`），支持直连官方、第三方中转站及无 Key 本地服务（如 Ollama / LM Studio）。

## 实用设置与小技巧

| 场景 | 操作方式 |
| --- | --- |
| **自定义特殊接口路径** | 接口地址末尾加 `#` 可跳过自动拼接 `/chat/completions` |
| **调整全帖抓取上限** | 全帖讨论默认抓取 `200` 楼，可在「设置 → 模型配置」调整为 `100 / 200 / 300 / 500` 楼 |
| **临时隐藏悬浮入口** | 长按帖子页右上角 `AI` 按钮打开菜单可临时隐藏，退出重新进帖自动恢复 |
| **排查跨版本兼容问题** | 在「设置 → 高级设置」中长按「当前版本」可一键复制脱敏诊断信息 |

## 致谢

- 感谢 [FluxDo](https://github.com/Lingyan000/fluxdo) 项目带来的启发
- 感谢 [libxposed](https://github.com/libxposed) 现代 Xposed API 框架
- 感谢 [Markwon](https://github.com/noties/Markwon) 提供的 Markdown 原生渲染支持

## 开源协议

本项目采用 [GPL-3.0](LICENSE) 协议开源。

## 免责声明

本项目仅供学习与个人研究使用。项目本身不提供、不内置任何 AI 接口或密钥，用户需自行配置第三方或自建服务并遵守其服务条款及当地法律法规。
