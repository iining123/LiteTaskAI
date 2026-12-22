"""Agent。所有 Agent 由同一个通用执行器运行，区别只在 agents.yaml 的配置：
prompt 文件、Tool 白名单、输出 schema、模型角色、上限。

需要确定性逻辑时挂 agent_hook 插件；需要独立扩容时换 deployment 插件。
"""
