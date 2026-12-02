# Proposal

## Why

用户希望在聊天中直接把文件交给 Kelsy，并通过几轮对话确认文件的主题、内容与用途，方便以后用团队的业务叫法找回文件。

## What Changes

- 左侧回形针增加通用文档附件草稿。发送时，带 `@Kelsy` 的附件交给 Kelsy；其余附件进入聊天文件传输分支，首版提示该能力尚未开放并保留草稿。
- 首版在个人 Kelsy 对话中支持单份 XLSX。导入后展示摘要和补充问题，在聊天里确认或更新对应文档的资料卡。
- 附件随问题发送时，绑定该附件的原件版本并继续问答。导入失败时保留草稿；问答失败后可用已导入版本重试。
- 复用通用文档存储与检索。顶部工作区入口继续用于浏览和编辑。格式处理器可扩展到 Word 和 PDF。

## Capabilities

### New Capabilities

- `kelsy-chat-document-intake` — 聊天附件分流、对话式资料卡确认和附件问答。

### Modified Capabilities

## Impact

影响 JavaFX 输入栏、聊天控制器、文档卡片展示和 Kelsy 对话上下文。依赖尚在变更目录中的 `add-kelsy-workspace-documents`，复用其导入、卡片修订与快照校验。通过搜索定位旧文档时沿用候选确认流程。
