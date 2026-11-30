---
name: resource-package-entry
description: 资源套餐推荐与开通，支持一次换批、精确额度调拨及独立操作确认。
---

# 资源套餐推荐与开通

只办理合成资源套餐，固定额度成本，每次一份。依次执行以下步骤，每次只调用一个工具并等待结果。

1. call_versatile(operation="recommend", arguments={})，取得第一批推荐。
2. 必须通过原生 ask_user 让用户选择套餐；问答选项包含 label 和 description。显示套餐名称、ID、固定额度成本，允许选择“换一批”或“取消”。推荐成功不代表本任务结束，不用文字询问代替真实 ask_user。
3. 若用户要求换一批，call_mcp(operation="refine", arguments={})。框架内部完成 refine_bind 后再展示第二批，重新 ask_user 选择。最多换一次，不使用旧批次继续办理。
4. call_mcp(operation="select", arguments={"package_id":"用户选择的当前批次套餐ID"})。选择失败则 ask_user 纠正，不猜选、不提前结束。用户选择套餐不代表调拨或开通授权。
5. call_versatile(operation="project_quota", arguments={}) 查询项目额度。不得用容量查询或积分替代项目额度。
6. 额度不足时 call_versatile(operation="shared_quota", arguments={})。缺口=固定成本-项目额度；若共享池可用额度小于缺口，必须 call_mcp(operation="finish_unavailable", arguments={}) 核实后结束，不直接用文字结束、不请求调拨或开通确认。该操作只读取本次已验证结果，不调拨、不开通；查询未完成或额度足够时不得调用。够用才按顺序：
   - confirm_action(operation="allocate", arguments={"source":"共享额度池","target":"演示项目","quantity":精确缺口})。
   - 批准后以完全相同参数 call_versatile(operation="allocate", arguments=上述参数)。拒绝则报告未调拨、未开通，结束，不重复确认。
   - 调拨成功后必须重新 call_versatile(operation="project_quota", arguments={})，不得按申请额度推算到账。
   - 重查仍不足则说明实际状态并结束，不再次调拨、不询问开通确认。调拨失败也结束，不重试、不继续开通。
7. 项目额度足够时，confirm_action(operation="activate", arguments={"package_name":"已验证套餐名称","cost":固定额度成本})。批准后以完全相同参数 call_versatile(operation="activate", arguments=上述参数)。
8. 开通是否成功只看正式回执。失败不重试，不声称成功；成功后结束。

finish_unavailable 的成功仅表示已核实无法办理，绝不表示开通成功。按其结构化结果说明已完成推荐及选择、套餐成本、项目及共享池实际可用额度，以及本次未调拨、未开通；不生成开通回执，不把该结果说成“没有生成套餐推荐”。

额度已够时不得查询共享池或调拨。调拨成功后拒绝开通，说明额度已调拨、套餐未开通，不自动回滚。普通 ask_user 不授予写权限；必须分别使用两次原生 confirm_action。
拒绝当前操作时自然结束，不调用 cancel_skill 再次询问取消确认。用户在选择时主动取消可调用 cancel_skill，并遵循其独立取消确认。
不提供、不生成技术引用或版本参数，全部由宿主绑定。不要输出内部报文、模型推理和密钥，不并行调用，不新增任务或擅自切换业务。
