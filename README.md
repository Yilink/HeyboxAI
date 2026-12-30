<p align="center">
  <img src="assets/icon.png" width="96" height="96" alt="HeyboxAI" />
</p>

<h1 align="center">HeyboxAI</h1>

<p align="center">
  小黑盒帖子 AI 总结与对话模块（基于 LSPosed / libxposed API 102）
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg" alt="GPL-3.0" /></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Xposed-LSPosed%20%2F%20API%20102-7C3AED.svg" alt="LSPosed API 102" />
</p>

## 功能一览

| 功能 | 说明 |
| --- | --- |
| **无缝融入帖子页** | 帖子右上角提供 `AI` 按钮，跟随深浅色主题、适配分屏小窗，长按可临时隐藏；也可从小黑盒「通用设置」直达设置页 |
| **完整整理主楼与讨论** | 自动提取主楼正文、外链文章、多楼层评论与折叠楼中楼，同步跟随当前排序（热门 / 正序 / 倒序）与「只看楼主」状态 |
| **灵活范围与水楼过滤** | 支持「仅看主楼 / 前 5 / 10 / 20 / 50 / 100 楼 / 全帖讨论」自由切换，默认前 50 楼并记住你的选择；默认过滤纯插眼、打卡等水楼，保留高赞、附图与楼主发言 |
| **流畅对话与后台续跑** | 流式输出、随时停止、重新生成并支持折叠展示思考过程；帖内关闭面板后后台继续生成，顶栏按钮呼吸提示，再次点开无缝续看 |
| **主楼看图（可选）** | 默认关闭，按需开启后首轮提问自动附带主楼配图（最多 4 张）；模型不支持识图时自动切换纯文本重试 |
| **多服务商与自定义** | 内置常见服务商预设，支持添加多个中转站或本地服务、拉取模型列表与测速；支持自定义快捷提问词与系统提示词 |
| **本地历史管理** | 对话记录自动保存在本地，可在设置中查看历史详情、一键跳回原帖继续聊，或单条/批量清理 |

## 安装与使用

1. 下载并安装 APK（无桌面图标），在 **LSPosed** 中启用模块并勾选「小黑盒」，强行停止后重启小黑盒。
2. 打开任意帖子点击右上角 **AI** 按钮，或前往小黑盒「我的 → 设置 → 通用设置 → HeyboxAI 设置」。
3. 在「供应商」中添加服务商并填写 API Key，拉取或选择模型即可开始使用。

> 兼容标准 OpenAI 格式接口（`/v1/chat/completions`），支持官方 API、第三方中转站及无需 Key 的本地模型服务（如 Ollama / LM Studio）。

## 致谢

- 感谢 [FluxDo](https://github.com/Lingyan000/fluxdo) 项目带来的设计启发
- 感谢 [libxposed](https://github.com/libxposed) 现代 Xposed API 框架
- 感谢 [Markwon](https://github.com/noties/Markwon) 提供的 Markdown 原生渲染支持

## 开源协议

本项目采用 [GPL-3.0](LICENSE) 协议开源。

## 免责声明

本项目仅供学习与个人研究使用。项目本身不提供、不内置任何 AI 接口或密钥，用户需自行配置第三方或自建服务，并遵守对应服务条款及当地法律法规。
