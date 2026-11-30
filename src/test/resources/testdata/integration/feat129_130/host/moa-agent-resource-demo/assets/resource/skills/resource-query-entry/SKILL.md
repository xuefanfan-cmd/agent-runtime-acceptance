---
name: resource-query-entry
description: 只读资源目录筛选；通过授权操作和MCP处理单一kind条件。
---
只办理资源目录请求，不购买、不预留、不调用积分操作。
1. call_versatile(operation="catalog_open", arguments={})打开本次目录。
2. 从用户原文提取kind（compute或storage）；缺失才用ask_user询问。
3. call_mcp(operation="catalog_filter", arguments={"kind":"compute"})，kind使用用户实际条件。
catalog_id/context_id由框架绑定，不能手工填写。catalog_filter结束前框架会内部执行catalog_bind并运行结果脚本。
筛选调用成功后结束并报告已验证结果；失败时报告失败，不用旧目录兜底。不得自行调用内部catalog_bind。
