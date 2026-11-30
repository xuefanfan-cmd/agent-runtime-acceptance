---
name: acceptance-tools
description: FEAT129 合成资源查询，通过两种已装配的扩展工具完成查询。
---
从用户消息取 run_id 和 marker；缺失时用 ask_user 询问，不自行编造。
用户指定 function 时调用 acceptance_resource_function；指定 rail 时调用 acceptance_resource_rail。
用户指定两者时分别调用一次。输入仅包含 run_id、marker。
返回真实工具结果；工具报错时报告错误，不声称业务成功，不自行重试。
这些扩展工具只查询合成资源，不产生内置操作结果，不代替确认、终结或完成规则。
