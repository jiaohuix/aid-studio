# 本地与 Agnes 模型接入记录

> 记录时间：2026-12-17。以下只描述协议、配置字段和已核验结果；真实密钥、实际服务地址与生成素材均不进入仓库。

## 1. 结论：哪里需要适配，哪里只做配置

| 模型 | 接入方式 | 是否改动模型服务接口 |
| --- | --- | --- |
| Agnes Image 2.0 Flash / Video 2.5 | 复用 AID 已有 `agnes` 服务商与 `agnes-image` / `agnes-video` 客户端，只补配置与能力声明 | 否 |
| 本地 Qwen-Image（`sd-server`） | 新增 `qwen-image` 协议适配器，直接走原生异步任务接口 | 否 |
| 本地 MiniMax-H3（ComfyUI `qf20`） | 新增 `local-h3-video` 协议适配器，走 ComfyUI `/prompt` → `/history` → `/view` | 否 |
| 本地 AudioCPP（TTS） | 新增 `openai-audio` 协议适配器，走 OpenAI 风格 `/v1/audio/speech` | 否 |
| OpenCode Go 文本网关（`deepseek-v4.1-flash`） | 新增 `opencode` 服务商与文本模型，复用 `openai-compatible-text` 客户端 | 否 |

没有修改 Qwen、H3、AudioCPP 的服务端协议；业务任务、余额预冻结/结算、统一轮询、素材归档全部沿用 AID 原有链路。

### Qwen-Image 为什么不直接复用 OpenAI 兼容入口

本地 `sd-server` 虽提供 `POST /v1/images/generations`，但该入口只读取
`prompt` / `n` / `size` / `output_format`，不接受该模型要求的 `sample_params`
（8 步 Turbo、移位后的 `custom_sigmas`、`txt_cfg=1.0`），也不会把请求转成参考图
`ref_images`。直接接会在无提示的情况下退回默认 20 步采样。原生异步接口
`POST /sdcpp/v1/img_gen` + `GET /sdcpp/v1/jobs/{id}` 同时满足采样参数、参考图与 Base64 结果，因此只在
AID 侧增加薄适配器。

### 本地 H3 为什么不直接复用官方 H3 协议

官方 `minimax-h3-video` 客户端面向厂商异步任务 API；本机部署暴露的是 ComfyUI graph API，
提交的是节点图且视频结果只在 `/view` 可取。`local-h3-video` 只封装上传首帧、构造已部署的
`qf20` 最快栈节点图、读取 history 与返回 `/view` 地址，后续下载转存 OSS 由 AID 通用任务完成逻辑处理。

### 本地 TTS 为什么需要新适配器

AID 现有音频客户端没有 `/v1/audio/speech` 协议；AudioCPP 返回的是同步原始 WAV 字节流，
不是异步任务 JSON。`openai-audio` 负责请求映射、WAV/MP3 识别、时长探测与 OSS 落库，并支持试听的
Base64 返回；`query()` 不会被调度（`usesSynchronousExecution=true`）。

## 2. 配置要点

配置全部保存在 AID 数据库或后台，不入 Git：

- 服务商 `provider_code`：`local-qwen`、`local-h3`、`local-audio`（可自定义，但同一媒体类型的客户端不能重复声明同一 code）。
- Qwen 模型：`protocol=qwen-image`、`api_suffix=/sdcpp/v1/img_gen`、服务商 `task_query_suffix=/sdcpp/v1/jobs/%s`；
  `capability_json` 使用 `sceneRules` 声明 `textToImage` / `imageToImage`，`sizeOptions` 可用 `1K`、`2K` 或合法 `WxH`，
  `aspectRatioOptions` 声明允许比例。
- H3 模型：`protocol=local-h3-video`、`api_suffix=/prompt`；`capability_json.sceneRules` 声明 `textToVideo` 与
  `imageToVideo`（`imageToVideo` 需 `allowedInputs:["text","firstFrame"]` 且必选首帧）。默认工作流限制为
  832×480、124 帧、24 fps、5 秒、16:9；当前适配器暂不支持尾帧、参考视频与参考音频。
  H3 是音画同出模型：`capability_json` 根节点必须声明 `supportsAudio:true`、`defaultAudio:true`，否则 AID 会按
  无声视频模型处理并可能走批量 TTS 配音。适配器默认保留 H3 原生音轨；显式 `audio=false` 时省略 AudioVAE 与
  `CreateVideo.audio` 分支（对应 CLI `--no-audio`）。默认音画同出路线不要再调用 `/storyboard/generate/audio/batch`。
- TTS 模型：`protocol=openai-audio`、`api_suffix=/v1/audio/speech`，真实模型编码填 AudioCPP 注册的
  `qwen3-base` / `qwen3-voicedesign`；`capability_json` 至少包含
  `ttsTextRequired:true`、`ttsVoiceRequired:true`、`audioFormatOptions:["wav"]`、`defaultAudioFormat:"wav"`。
  音色库中为该模型增加 `voice_code=sumi` 的启用音色记录。
- 本地服务只需在 AID 运行环境可达的前提下配置服务商 `base_url`；若 AID 运行在容器内而模型只监听宿主机回环地址，
  应使用仅绑定 Docker 网关的临时转发，不要把模型端口改为公网监听。
- 后台连通性测试要求模型存在非空 `api_key` 字段；本地服务可填任意占位值，适配器按服务实际鉴权要求决定是否发送。
- 文本模型：`protocol=openai-compatible-text`，`base_url` 只填网关 origin（不能带路径），模型
  `api_suffix` 填完整推理路径，`extra_headers` 配 `x-opencode-session`（该网关必须带会话头，值与创建模型时一致即可）；
  并将模型 ID 追加进 `aid_ai_model_func_config` 的文本模型池，否则项目级场景解析会报“模型未配置”。

## 3. 已核验结果

| 检查 | 结果 |
| --- | --- |
| 单元测试（Agnes 尺寸白名单、Qwen 尺寸解析、H3 参数校验与音频分支、音频语言映射） | 13 个测试全部通过 |
| AID 后台模型测试：本地 Qwen-Image | 成功生成 832×480 图片；Qwen 日志确认使用 8 步采样，约 16 s |
| AID 后台模型测试：本地 H3 文生视频 | 成功生成 832×480 / 124 帧视频，约 60 s 内完成 |
| AID 后台模型测试：本地 H3 首帧图生视频 | 使用公开首帧 URL 成功生成视频（上传首帧、构图与取件链路通过） |
| AID 媒体任务：Qwen 图片 | `SUCCEEDED`，OSS/本地存储 URL 落库，`billingStatus=SUCCESS` |
| AID 媒体任务：H3 文生视频 | `SUCCEEDED`，原始 `/view` 地址已转存为平台素材 URL，时长自动探测为 6 s |
| AID 语音试听：AudioCPP | 成功返回 `audioBase64`（RIFF/WAV，约 3.44 s）；未回退到旧供应商 |
| AID 后台模型测试：Agnes Image 2.0 Flash | 成功，走 `agnes-image` 既有实现 |
| AID 后台模型测试：Agnes Video 2.5 | 请求成功到达 Agnes，但返回 `HTTP 403 insufficient_user_quota`（账户余额为 0）；等待充值后复测 |
| 直接 API 冒烟：Agnes Video 2.5 | 2026-12-16 直接调用 4 秒 720P 文本模式并轮询至 `completed`，确认协议映射正确 |
| AID 文本模型连通性 + 实际任务 | `deepseek-v4.1-flash` 返回 `OK`，用户侧文本任务成功；后续小说改编剧本与分镜脚本生成均走该模型 |
| 四类固定样片全流程 | 赛博朋克/动漫/末日/现实电影均完成素材提取→形态设定→分镜脚本→分镜图→H3 原生音画视频→本地 FFmpeg 导出；P0 已移除错误叠加的 TTS，四部成片用原始 H3 音轨重导；详见 `deploy/lab/samples.md` |
| 本地 TTS 批量配音 | 仅作为初版错误路线排查/适配器验证：曾按角色绑定到 AudioCPP `sumi` 合成并贴回；P0 已软删除该批 TTS 音频记录、取消配音成片选中，最终样片不使用 TTS |
| H3 原生音轨路由 | 能力声明 `supportsAudio/defaultAudio` 后，分镜视频报价对默认、`generateAudio=true`、`generateAudio=false` 三种请求均返回成功；`LocalH3VideoProviderClient` 新增 audio 分支测试通过；四部成片全片解码零错误 |
| H3 提示词控制试验（3 个新视频） | 正确 I2VA 三段式 + `(S1)` + `<d>[Chinese]` 后：B 台词 ASR 命中、无对白对照无人声、短句 A 仍不匹配；三条均带 5.17s 原生音轨；证明提示词控制存在但非 100%，详见实验目录 `prompt-control-test` 与 `samples.md` |
| 已修复的首帧读取链路 | 平台下发的完整本站素材 URL 会先归一化回 `/profile` 本地路径再读取，避免私网/回环资源地址被 SSRF 策略拒绝；真实分镜视频任务验证通过 |

## 4. 待完成与已知边界

- 首帧图生视频已在“分镜→视频”完整任务内验证；本地 H3 只支持单首帧输入，尾帧/多参考图会明确拒绝。
- Agnes 视频 2.5 的付费调用受账户余额限制；能力与计费按 2026-12 官方文档更新，Image 2.0 Flash 的定价仍沿用仓库既有低价策略，未擅自改成 0。
- 当前文本模型未声明图像输入，样片评分为流程、技术指标、分镜结构与 Prompt 质量分，不包含视觉审美主观分。
- 分镜 Agent 的场景引用遗漏（末日第 14 镜）、现实电影分镜数膨胀、旁白进入配音/字幕链路等问题及已做的 prompt 改进见 `deploy/lab/samples.md`。
- H3 原生对白只达到“提示词可控但非确定性”：短句/咬字会失败，缺失或漂移对白必须由后续 QC/提示词迭代处理；不能用 TTS 兜底后叠在原声上。
- 参考音频、音色克隆、H3 `ref_audios` 与后续参考音频复用本轮明确不做，规划见 `deploy/lab/future-reference-audio.md`。
