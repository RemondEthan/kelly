# Proposal

## Why

Kelsy 已通过 AgentScope 处理对话并调用知识库和待办工具。用户需要能用一句自然语言发起检索、读取本地文件或操作待办，并让 Agent 根据每一步的实际结果决定后续动作和答复。

## What Changes

- 将现有助手入口的自然语言请求交给 HarnessAgent，根据工具结果继续调用、向用户澄清或给出最终答复。
- 复用知识库检索、归档和待办工具，增加独立的网页搜索与本地文件读取工具。网页搜索由可配置的服务提供，本地读取按文件类型提取内容。
- 统一工具结果中的状态、来源和截断信息，通过现有对话流显示工具进度与最终回复。
- 保留房间 @ 提及、普通聊天、显式斜杠命令以及现有知识库和待办数据。首期将“打开”定义为读取文件供 Agent 理解。

## Capabilities

### New Capabilities

- `kelsy-agent-turn`：对话中的工具调用循环、反馈、结束条件与入口兼容性。
- `kelsy-retrieval-tools`：知识检索、网页搜索和类型化本地文件读取。

### Modified Capabilities

## Impact

涉及 `LocalAssistantService`、AgentScope 工具注册、模型和搜索配置、用户工作区以及 JavaFX 对话事件。预计增加文件提取依赖。首期新增工具限检索与读取，写操作沿用现有知识库和待办能力。
