# Proposal

## Why

用户需要把 Excel 导入 Kelsy 工作区，用业务描述找回目标文件，并在确认文件后核对数据或计算结果。文件名和列名往往缺少团队常用的称呼与业务口径，因此导入流程需要提供自动摘要和可补充的资料卡。

## What Changes

- 新增通用工作区文档存储及导入入口。首版导入 XLSX，保留原件并自动生成可编辑资料卡。
- 结合文件名、资料卡和工作簿结构检索文档，展示候选及匹配理由。用户确认具体版本后，继续处理原问题。
- 基于已确认的原始工作簿查看结构、分页读取和执行单表计算，提供可点击的工作表与单元格范围引用。
- 首版仅在个人 Kelsy 对话中开放文档检索和问答。后续 Word 和 PDF 可接入同一文档流程。

## Capabilities

### New Capabilities

- `kelsy-workspace-documents` — 工作区文档导入、资料卡、自然语言定位和对话内版本确认。
- `kelsy-excel-qa` — 已确认工作簿的结构查看、范围读取、确定性计算和表格引用。

### Modified Capabilities

## Impact

涉及 JavaFX 工作区与聊天界面、`KelsyRuntime`、`LocalAssistantService`、AgentScope 工具与本地 SQLite 检索。与进行中的 `upgrade-kelsy-agent-loop` 共用 XLSX 提取实现，工作区托管文档的读取入口统一执行确认校验。
