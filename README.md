<p align="center">
  <img src="assets/icon.png" width="96" height="96" alt="HeyboxAI" />
</p>

<h1 align="center">HeyboxAI</h1>

<p align="center">
  小黑盒帖子 AI 总结与对话模块
</p>

## 功能

- 在帖子页右上角添加 `AI` 入口，跟随小黑盒深浅色主题、兼容分屏小窗，长按可临时隐藏；同时在小黑盒「通用设置」中提供设置入口
- 总结正文、评论及折叠楼中楼，跟随当前排序（热门 / 正序 / 倒序）与只看楼主状态，支持开关过滤灌水
- 支持按需切换读取范围（仅看主楼、前 5 / 10 / 20 / 50 / 100 楼、全帖讨论），支持多轮追问与重新生成
- 支持流式输出、随时停止、折叠展示推理思考过程、显示真实 Token 用量，以及可选的主楼看图识帖（默认关闭）
- 支持多服务商管理、自定义快捷指令与系统提示词，可直接拉取模型列表与测速，历史会话保存在本地

## 使用

1. 安装 APK（无桌面图标），在 LSPosed 中启用模块并勾选「小黑盒」，重启小黑盒
2. 打开任意帖子，点击右上角 **AI** 按钮，进入设置添加服务商并填入 API Key 即可

接口支持标准 OpenAI 格式（`/v1/chat/completions`），可直连官方、使用自定义中转站（URL 末尾加 `#` 可跳过自动补路径）或本地服务

## 致谢

- 感谢 [FluxDo](https://github.com/Lingyan000/fluxdo) 项目带来的启发
- 感谢 [libxposed](https://github.com/libxposed) 现代 Xposed API 框架
- 感谢 [Markwon](https://github.com/noties/Markwon) 提供的 Markdown 原生渲染支持

## 开源协议

本项目采用 [GPL-3.0](LICENSE) 协议开源

## 免责声明

本项目仅供学习与个人研究使用。项目本身不提供、不内置任何 AI 接口或密钥，用户需自行配置第三方或自建服务并遵守其服务条款及当地法律法规。
