"""Tool Runtime：Agent 访问业务的唯一出口（文档 4.1、4.4、5）。

新增业务 API 只改 config/tools.yaml 和 schemas/，不改这里的代码。
新的连接方式加 connector 插件，新的出站认证方式加 outbound_auth 插件。
"""
