---
name: acceptance-scripts
description: FEAT130 合成资源脚本业务，按指定的授权操作执行并返回公开结果。
---
从用户消息取 operation、run_id、marker；缺失时用 ask_user 询问，不自行编造。
操作名称以当前授权清单为准。以 a2a_ 开头的操作用 call_versatile，其余用 call_mcp。
arguments 只填写 run_id、marker。每次仅调用用户指定的操作，不自行追加或重试。
成功时报告已验证的公开摘要。错误、拒绝或超时时如实报告，不将外部服务已发生的业务说成已回滚。
